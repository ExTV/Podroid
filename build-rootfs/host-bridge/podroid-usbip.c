/*
 * Podroid - Rootless Podman for Android
 * Copyright (C) 2024-2026 Podroid contributors
 *
 * podroid-usbip - guest side of USB passthrough on the UML backend.
 *
 * Keeps one connection parked at the host (see podroid-usbip.c in the source
 * root). When Android hands over a device the host answers
 * "ATTACH <speed> <devid>", and the socket goes to the kernel's USB/IP virtual
 * controller, which owns it from then on. Then the next connection is parked.
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <netinet/tcp.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#define HOST_ADDR "10.0.2.100"
#define HOST_PORT 3240
#define VHCI "/sys/devices/platform/vhci_hcd.0"
#define HELLO "PODROID-USB 1\n"
#define PORT_FREE 4		/* VDEV_ST_NULL */
#define SPEED_SUPER 5
#define RETRY_S 3
#define TC_PRIO_CONTROL 7	/* podroid-network exempts it from the bandwidth limit */

static int park(void)
{
	struct sockaddr_in sa = { .sin_family = AF_INET, .sin_port = htons(HOST_PORT) };
	int fd, one = 1, priority = TC_PRIO_CONTROL;

	inet_pton(AF_INET, HOST_ADDR, &sa.sin_addr);
	fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
	if (fd < 0)
		return -1;
	setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
	setsockopt(fd, SOL_SOCKET, SO_PRIORITY, &priority, sizeof(priority));
	if (connect(fd, (struct sockaddr *)&sa, sizeof(sa)) < 0 ||
	    write(fd, HELLO, strlen(HELLO)) != (ssize_t)strlen(HELLO)) {
		close(fd);
		return -1;
	}
	return fd;
}

/* One byte at a time: whatever follows the newline belongs to the kernel. */
static int read_line(int fd, char *buf, size_t size)
{
	size_t n = 0;

	while (n + 1 < size) {
		ssize_t r = read(fd, buf + n, 1);

		if (r < 0 && errno == EINTR)
			continue;
		if (r <= 0)
			return -1;
		if (buf[n] == '\n') {
			buf[n] = 0;
			return 0;
		}
		n++;
	}
	return -1;
}

static int free_port(int speed)
{
	const char *want = speed >= SPEED_SUPER ? "ss" : "hs";
	char line[256], hub[8];
	int port, state, found = -1;
	FILE *f = fopen(VHCI "/status", "re");

	if (!f)
		return -1;
	while (found < 0 && fgets(line, sizeof(line), f))
		if (sscanf(line, "%7s %d %d", hub, &port, &state) == 3 &&
		    !strcmp(hub, want) && state == PORT_FREE)
			found = port;
	fclose(f);
	return found;
}

static int attach(int fd, int speed, unsigned int devid)
{
	int port = free_port(speed), rc;
	FILE *f;

	if (port < 0) {
		fprintf(stderr, "podroid-usbip: no free USB port\n");
		return -1;
	}
	f = fopen(VHCI "/attach", "we");
	if (!f)
		return -1;
	fprintf(f, "%d %d %u %d", port, fd, devid, speed);
	rc = fclose(f);
	if (rc)
		fprintf(stderr, "podroid-usbip: attach: %s\n", strerror(errno));
	else
		printf("attached device %u on port %d, speed %d\n", devid, port, speed);
	return rc;
}

int main(void)
{
	setvbuf(stdout, NULL, _IOLBF, 0);
	if (access(VHCI "/attach", W_OK)) {
		fprintf(stderr, "podroid-usbip: this kernel has no USB/IP controller\n");
		return 1;
	}
	for (;;) {
		char line[64];
		unsigned int devid;
		int speed, ok = 0, fd = park();

		if (fd >= 0) {
			if (!read_line(fd, line, sizeof(line)) &&
			    sscanf(line, "ATTACH %d %u", &speed, &devid) == 2)
				ok = !attach(fd, speed, devid);
			close(fd);
		}
		if (!ok)
			sleep(RETRY_S);
	}
}
