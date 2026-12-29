package com.excp.podroid.engine.avf

/** Known host-specific AVF problems that make the Auto backend choice avoid AVF. */
object AvfHostQuirks {
    /**
     * True when AVF is known to freeze the whole device (until the hardware
     * watchdog resets it) with this SoC, so Auto must pick QEMU instead.
     * Keyed on the SoC model, not the hypervisor: other chips using the same
     * hypervisor run AVF fine. MT6993 is the MediaTek Dimensity 9500.
     *
     * The trigger is CONFIG_ARM64_HAFT in the guest kernel, which Podroid's
     * kernel now has off. Drop the entry once that kernel is confirmed to boot
     * on this SoC; a wrong guess here reboots the user's phone.
     */
    fun autoAvoidsAvf(socModel: String?): Boolean =
        socModel?.trim()?.startsWith("MT6993", ignoreCase = true) == true
}
