/*
 * Podroid - Rootless Podman for Android
 * Copyright (C) 2024-2026 Podroid contributors
 *
 * podroid-usbip - serves one Android USB device to a UML guest over USB/IP.
 *
 *   libpodroid-usbip.so <app socket>
 *
 * UML has no bus to plug a device into, so its guest uses the kernel's USB/IP
 * virtual controller. The network router (QEMU's SLIRP) runs one copy of this
 * program per guest connection, with that connection on fds 0, 1 and 2:
 *
 *   guest -> "PODROID-USB 1\n", then the connection is parked
 *   app   -> one byte carrying the opened usbfs fd (SCM_RIGHTS)
 *   app   <- "OK\n" or "ERR <reason>\n"
 *   guest <- "ATTACH <speed> <devid>\n", then the USB/IP command stream
 *
 * Either side closing its end releases the device. Never write diagnostics to
 * stdout or stderr: both are the guest's connection.
 */
#define _GNU_SOURCE
#include <endian.h>
#include <errno.h>
#include <linux/usbdevice_fs.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/uio.h>
#include <sys/un.h>
#include <unistd.h>

#define CMD_SUBMIT 1u
#define CMD_UNLINK 2u
#define RET_SUBMIT 3u
#define RET_UNLINK 4u

#define FLAG_SHORT_NOT_OK 0x0001u
#define FLAG_ZERO_PACKET 0x0040u

#define SETUP_LEN 8
#define ISO_DESC_LEN 16
#define MAX_TRANSFER (16 * 1024 * 1024)
#define MAX_ISO_PACKETS 1024
#define HELLO "PODROID-USB 1\n"
#define HELLO_TIMEOUT_MS 10000

/* USB/IP wire header: 48 bytes, big endian apart from the setup packet. */
struct wire {
	uint32_t command, seqnum, devid, direction, ep;
	union {
		struct {
			uint32_t flags;
			int32_t length, start_frame, packets, interval;
			uint8_t setup[SETUP_LEN];
		} submit;
		struct {
			int32_t status, actual, start_frame, packets, errors;
			uint8_t pad[8];
		} ret;
		struct {
			uint32_t seqnum;
			uint8_t pad[24];
		} unlink;
		struct {
			int32_t status;
			uint8_t pad[24];
		} unlinked;
	} u;
};
_Static_assert(sizeof(struct wire) == 48, "USB/IP header must be 48 bytes");

struct pending {
	struct pending *next;
	uint32_t seqnum;
	uint32_t unlink_seqnum;
	int unlinked;
	int in;
	int length;		/* what the guest asked for, without the setup packet */
	uint8_t *data;		/* follows this struct */
	struct usbdevfs_urb urb;
};

static struct pending *pending;
static int usb = -1;
static uint8_t descriptors[65536];
static size_t descriptors_len;
static int config = -1;
static uint8_t claimed[256], altered[256];

static int read_full(int fd, void *buf, size_t len)
{
	uint8_t *p = buf;

	while (len) {
		ssize_t n = read(fd, p, len);

		if (n < 0 && errno == EINTR)
			continue;
		if (n <= 0)
			return -1;
		p += n;
		len -= (size_t)n;
	}
	return 0;
}

static int write_full(int fd, const void *buf, size_t len)
{
	const uint8_t *p = buf;

	while (len) {
		ssize_t n = write(fd, p, len);

		if (n < 0 && errno == EINTR)
			continue;
		if (n <= 0)
			return -1;
		p += n;
		len -= (size_t)n;
	}
	return 0;
}

/*
 * One write for header and payload. Two would leave the payload waiting for the
 * router to acknowledge the header, some 40 ms per transfer.
 */
static int write_pair(int fd, const void *head, size_t head_len,
		      const void *data, size_t len)
{
	struct iovec iov[2] = {
		{ (void *)head, head_len }, { (void *)data, len },
	};
	ssize_t n;

	do
		n = writev(fd, iov, len ? 2 : 1);
	while (n < 0 && errno == EINTR);
	if (n < 0)
		return -1;
	if ((size_t)n < head_len)
		return write_full(fd, (const uint8_t *)head + n, head_len - (size_t)n) ||
		       write_full(fd, data, len) ? -1 : 0;
	n -= (ssize_t)head_len;
	return write_full(fd, (const uint8_t *)data + n, len - (size_t)n);
}

/*
 * The router's end of the connection batches small writes until the last one is
 * acknowledged, so acknowledge at once. The kernel clears this as it goes.
 */
static void ack_now(void)
{
	int one = 1;

	setsockopt(0, IPPROTO_TCP, TCP_QUICKACK, &one, sizeof(one));
}

static int control_in(uint8_t type, uint8_t request, void *data, uint16_t len)
{
	struct usbdevfs_ctrltransfer c = {
		.bRequestType = type, .bRequest = request,
		.wLength = len, .timeout = 1000, .data = data,
	};

	return ioctl(usb, USBDEVFS_CONTROL, &c);
}

/* Calls fn(descriptor) for every descriptor of configuration `value`. */
static void each_descriptor(int value, void (*fn)(const uint8_t *))
{
	size_t at = 18;

	while (at + 9 <= descriptors_len) {
		const uint8_t *c = descriptors + at;
		size_t total = c[2] | (size_t)c[3] << 8, end, off;

		if (c[1] != 2 || total < 9)
			return;
		end = at + total < descriptors_len ? at + total : descriptors_len;
		if (value < 0 || c[5] == value)
			for (off = at; off + 2 <= end && descriptors[off] >= 2 &&
			     off + descriptors[off] <= end; off += descriptors[off])
				fn(descriptors + off);
		at += total;
	}
}

static int claim_errno, claim_count;

static void claim_interface(const uint8_t *d)
{
	struct usbdevfs_disconnect_claim dc = { 0 };
	unsigned int n;

	if (d[1] != 4 || d[0] < 9 || claimed[d[2]])
		return;
	n = d[2];
	dc.interface = n;
	/* Take it from the phone's own driver (usb-storage, for one). */
	if (ioctl(usb, USBDEVFS_DISCONNECT_CLAIM, &dc) < 0) {
		if (errno == ENOTTY) {
			struct usbdevfs_ioctl cmd = {
				.ifno = (int)n, .ioctl_code = USBDEVFS_DISCONNECT,
			};

			ioctl(usb, USBDEVFS_IOCTL, &cmd);
			if (ioctl(usb, USBDEVFS_CLAIMINTERFACE, &n) == 0)
				goto ok;
		}
		claim_errno = errno;
		return;
	}
ok:
	claimed[n] = 1;
	claim_count++;
}

/* Hands the interfaces back, and lets the phone's drivers bind again. */
static void release_interfaces(int reconnect)
{
	unsigned int n;

	for (n = 0; n < 256; n++) {
		struct usbdevfs_ioctl cmd = {
			.ifno = (int)n, .ioctl_code = USBDEVFS_CONNECT,
		};

		if (!claimed[n])
			continue;
		ioctl(usb, USBDEVFS_RELEASEINTERFACE, &n);
		if (reconnect)
			ioctl(usb, USBDEVFS_IOCTL, &cmd);
		claimed[n] = altered[n] = 0;
	}
	claim_count = 0;
}

static int claim_all(void)
{
	claim_errno = 0;
	each_descriptor(config, claim_interface);
	return claim_count || !claim_errno ? 0 : -claim_errno;
}

static int high_speed_bulk;

static void note_bulk(const uint8_t *d)
{
	if (d[1] == 5 && d[0] >= 7 && (d[3] & 3) == 2 &&
	    (d[4] | d[5] << 8) >= 512)
		high_speed_bulk = 1;
}

/* Kernels before 4.14 cannot report the speed, so read it off the descriptors. */
static int device_speed(void)
{
	int s = ioctl(usb, USBDEVFS_GET_SPEED);

	if (s >= 1)
		return s > 5 ? 5 : s;
	if (descriptors[7] == 9)
		return 5;
	each_descriptor(-1, note_bulk);
	return high_speed_bulk ? 3 : 2;
}

static int reply_submit(uint32_t seqnum, int status, int actual, int packets,
			const void *data, size_t len)
{
	struct wire w;
	int i;

	memset(&w, 0, sizeof(w));
	w.command = htobe32(RET_SUBMIT);
	w.seqnum = htobe32(seqnum);
	w.u.ret.status = (int32_t)htobe32((uint32_t)status);
	w.u.ret.actual = (int32_t)htobe32((uint32_t)actual);
	w.u.ret.packets = (int32_t)htobe32((uint32_t)packets);
	if (write_pair(1, &w, sizeof(w), data, len))
		return -1;
	for (i = 0; i < packets; i++) {
		static const uint8_t none[ISO_DESC_LEN];

		if (write_full(1, none, sizeof(none)))
			return -1;
	}
	return 0;
}

static int reply_unlink(uint32_t seqnum, int status)
{
	struct wire w;

	memset(&w, 0, sizeof(w));
	w.command = htobe32(RET_UNLINK);
	w.seqnum = htobe32(seqnum);
	w.u.unlinked.status = (int32_t)htobe32((uint32_t)status);
	return write_full(1, &w, sizeof(w));
}

/*
 * Requests that change state usbfs tracks have to go through their own ioctls.
 * Returns 1 for an ordinary request, else 0 or a negative errno.
 */
static int special_request(const uint8_t *s)
{
	unsigned int value = s[2] | (unsigned int)s[3] << 8;
	unsigned int index = s[4] | (unsigned int)s[5] << 8;

	if (s[0] == 0x00 && s[1] == 9) {			/* SET_CONFIGURATION */
		int want = (int)(value & 0xff), n;

		if (want == 0)
			return 0;
		if (want == config) {
			/* Already set. Only undo the alternate settings a previous
			 * driver chose, as a real SET_CONFIGURATION would. */
			for (n = 0; n < 256; n++) {
				struct usbdevfs_setinterface si = { .interface = (unsigned int)n };

				if (altered[n] && ioctl(usb, USBDEVFS_SETINTERFACE, &si) == 0)
					altered[n] = 0;
			}
			return 0;
		}
		release_interfaces(0);
		if (ioctl(usb, USBDEVFS_SETCONFIGURATION, &want) < 0) {
			int e = errno;

			claim_all();
			return -e;
		}
		config = want;
		return claim_all();
	}
	if (s[0] == 0x01 && s[1] == 11) {			/* SET_INTERFACE */
		struct usbdevfs_setinterface si = { .interface = index & 0xff, .altsetting = value };

		if (ioctl(usb, USBDEVFS_SETINTERFACE, &si) < 0)
			return -errno;
		altered[index & 0xff] = value != 0;
		return 0;
	}
	if (s[0] == 0x02 && s[1] == 1 && value == 0) {		/* CLEAR_FEATURE(HALT) */
		unsigned int ep = index & 0xff;

		return ioctl(usb, USBDEVFS_CLEAR_HALT, &ep) < 0 ? -errno : 0;
	}
	return 1;
}

static int handle_submit(const struct wire *w)
{
	uint32_t seqnum = be32toh(w->seqnum), ep = be32toh(w->ep);
	uint32_t flags = be32toh(w->u.submit.flags);
	int length = (int)be32toh((uint32_t)w->u.submit.length);
	int packets = (int)be32toh((uint32_t)w->u.submit.packets);
	int in = be32toh(w->direction) != 0, control = ep == 0, rc;
	size_t room, setup = control ? SETUP_LEN : 0;
	struct pending *p;

	if (length < 0 || length > MAX_TRANSFER || ep > 15 || packets > MAX_ISO_PACKETS)
		return -1;
	room = (size_t)length;
	if (control) {
		size_t want = w->u.submit.setup[6] | (size_t)w->u.submit.setup[7] << 8;

		/* usbfs insists on a buffer of the full wLength. */
		if (want > room)
			room = want;
	}
	p = calloc(1, sizeof(*p) + setup + room);
	if (!p)
		return -1;
	p->data = (uint8_t *)(p + 1);
	if (!in && length && read_full(0, p->data + setup, (size_t)length))
		goto fail;
	if (packets > 0) {
		/* Isochronous (webcams, audio) is not supported: keep the stream in
		 * step and refuse the transfer. */
		for (rc = 0; rc < packets; rc++) {
			uint8_t desc[ISO_DESC_LEN];

			if (read_full(0, desc, sizeof(desc)))
				goto fail;
		}
		free(p);
		return reply_submit(seqnum, -EINVAL, 0, packets, NULL, 0);
	}
	if (control) {
		memcpy(p->data, w->u.submit.setup, SETUP_LEN);
		rc = special_request(p->data);
		if (rc <= 0) {
			free(p);
			return reply_submit(seqnum, rc, 0, 0, NULL, 0);
		}
		in = p->data[0] >> 7;
		room = p->data[6] | (size_t)p->data[7] << 8;
	}

	p->seqnum = seqnum;
	p->in = in;
	p->length = length;
	/* usbfs treats a bulk request on an interrupt endpoint as an interrupt one. */
	p->urb.type = control ? USBDEVFS_URB_TYPE_CONTROL : USBDEVFS_URB_TYPE_BULK;
	p->urb.endpoint = (unsigned char)(ep | (in && !control ? 0x80 : 0));
	p->urb.buffer = p->data;
	p->urb.buffer_length = (int)(setup + (control ? room : (size_t)length));
	if (in && (flags & FLAG_SHORT_NOT_OK))
		p->urb.flags |= USBDEVFS_URB_SHORT_NOT_OK;
	if (!in && !control && (flags & FLAG_ZERO_PACKET))
		p->urb.flags |= USBDEVFS_URB_ZERO_PACKET;
	p->urb.usercontext = p;
	if (ioctl(usb, USBDEVFS_SUBMITURB, &p->urb) < 0) {
		rc = -errno;
		free(p);
		return rc == -ENODEV ? -1 : reply_submit(seqnum, rc, 0, 0, NULL, 0);
	}
	p->next = pending;
	pending = p;
	return 0;
fail:
	free(p);
	return -1;
}

static int handle_unlink(const struct wire *w)
{
	uint32_t victim = be32toh(w->u.unlink.seqnum);
	struct pending *p;

	for (p = pending; p; p = p->next) {
		if (p->seqnum != victim || p->unlinked)
			continue;
		/* Answered from reap(): the buffer is in use until then. */
		p->unlinked = 1;
		p->unlink_seqnum = be32toh(w->seqnum);
		ioctl(usb, USBDEVFS_DISCARDURB, &p->urb);
		return 0;
	}
	return reply_unlink(be32toh(w->seqnum), 0);	/* already completed */
}

/* Sends every finished transfer. Fails once the device or the guest is gone. */
static int reap(void)
{
	for (;;) {
		struct usbdevfs_urb *urb;
		struct pending *p, **pp;
		int actual, rc;

		if (ioctl(usb, USBDEVFS_REAPURBNDELAY, &urb) < 0) {
			if (errno == EINTR)
				continue;
			return errno == EAGAIN ? 0 : -1;
		}
		p = urb->usercontext;
		for (pp = &pending; *pp != p; pp = &(*pp)->next)
			;
		*pp = p->next;
		if (p->unlinked) {
			rc = reply_unlink(p->unlink_seqnum, -ECONNRESET);
		} else {
			int control = urb->type == USBDEVFS_URB_TYPE_CONTROL;

			actual = urb->actual_length < p->length ? urb->actual_length : p->length;
			rc = reply_submit(p->seqnum, urb->status, actual, 0,
					  p->data + (control ? SETUP_LEN : 0),
					  p->in ? (size_t)actual : 0);
		}
		free(p);
		if (rc)
			return -1;
	}
}

static void serve(int app)
{
	for (;;) {
		struct pollfd fds[3] = {
			{ .fd = 0, .events = POLLIN },
			{ .fd = usb, .events = POLLOUT },
			{ .fd = app, .events = POLLIN },
		};
		struct wire w;

		if (poll(fds, 3, -1) < 0) {
			if (errno == EINTR)
				continue;
			return;
		}
		if (fds[2].revents)		/* the app let go of the device */
			return;
		if (fds[1].revents && reap())
			return;
		if (fds[1].revents & (POLLERR | POLLHUP | POLLNVAL))
			return;
		if (!fds[0].revents)
			continue;
		if (read_full(0, &w, sizeof(w)))
			return;
		ack_now();
		switch (be32toh(w.command)) {
		case CMD_SUBMIT:
			if (handle_submit(&w))
				return;
			break;
		case CMD_UNLINK:
			if (handle_unlink(&w))
				return;
			break;
		default:
			return;
		}
	}
}

static int connect_app(const char *path)
{
	struct sockaddr_un sa = { .sun_family = AF_UNIX };
	int fd;

	if (strlen(path) >= sizeof(sa.sun_path))
		return -1;
	strcpy(sa.sun_path, path);
	fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
	if (fd >= 0 && connect(fd, (struct sockaddr *)&sa, sizeof(sa)) < 0) {
		close(fd);
		return -1;
	}
	return fd;
}

/* Parks until the app sends a device, or either side goes away. */
static int wait_for_device(int app)
{
	union {
		struct cmsghdr align;
		char space[CMSG_SPACE(sizeof(int))];
	} control;
	struct pollfd fds[2] = {
		{ .fd = app, .events = POLLIN },
		{ .fd = 0, .events = POLLIN },
	};
	char byte;
	struct iovec iov = { &byte, 1 };
	struct msghdr msg = {
		.msg_iov = &iov, .msg_iovlen = 1,
		.msg_control = &control, .msg_controllen = sizeof(control),
	};
	struct cmsghdr *c;
	int fd = -1;

	while (poll(fds, 2, -1) < 0)
		if (errno != EINTR)
			return -1;
	if (fds[1].revents)	/* nothing to say before ATTACH, so the guest left */
		return -1;
	if (recvmsg(app, &msg, MSG_CMSG_CLOEXEC) <= 0)
		return -1;
	c = CMSG_FIRSTHDR(&msg);
	if (c && c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS)
		memcpy(&fd, CMSG_DATA(c), sizeof(fd));
	return fd;
}

static int open_device(char *line, size_t size)
{
	struct usbdevfs_connectinfo ci = { 0 };
	uint8_t current = 0;
	ssize_t n;
	int rc;

	n = pread(usb, descriptors, sizeof(descriptors), 0);
	if (n < 18)
		return n < 0 ? -errno : -EIO;
	descriptors_len = (size_t)n;
	if (control_in(0x80, 8, &current, 1) == 1)	/* GET_CONFIGURATION */
		config = current;
	else if (descriptors_len > 23)
		config = descriptors[18 + 5];
	rc = claim_all();
	if (rc)
		return rc;
	ioctl(usb, USBDEVFS_CONNECTINFO, &ci);
	snprintf(line, size, "ATTACH %d %u\n", device_speed(), 1u << 16 | (ci.devnum & 0xffff));
	return 0;
}

int main(int argc, char **argv)
{
	struct pollfd hello = { .fd = 0, .events = POLLIN };
	char buf[sizeof(HELLO)] = "", line[64];
	int app, rc, one = 1;

	signal(SIGPIPE, SIG_IGN);
	if (argc != 2)
		return 2;
	if (poll(&hello, 1, HELLO_TIMEOUT_MS) != 1 ||
	    read_full(0, buf, sizeof(HELLO) - 1) || strcmp(buf, HELLO))
		return 1;
	setsockopt(1, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
	app = connect_app(argv[1]);
	if (app < 0)
		return 1;
	usb = wait_for_device(app);
	if (usb < 0)
		return 1;
	rc = open_device(line, sizeof(line));
	if (rc) {
		snprintf(line, sizeof(line), "ERR %s\n", strerror(-rc));
		write_full(app, line, strlen(line));
		return 1;
	}
	if (write_full(1, line, strlen(line)) == 0 && write_full(app, "OK\n", 3) == 0)
		serve(app);
	release_interfaces(1);
	/* Exiting closes the usbfs fd, which cancels whatever is still in flight. */
	return 0;
}
