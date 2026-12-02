package com.excp.podroid.engine.avf

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AvfHostQuirksTest {
    @Test fun mt6993_avoided() = assertTrue(AvfHostQuirks.autoAvoidsAvf("MT6993"))
    @Test fun lowercase_avoided() = assertTrue(AvfHostQuirks.autoAvoidsAvf("mt6993"))
    @Test fun variantSuffix_avoided() = assertTrue(AvfHostQuirks.autoAvoidsAvf(" MT6993Z/CZA "))
    @Test fun otherSoc_notAvoided() = assertFalse(AvfHostQuirks.autoAvoidsAvf("MT6991"))
    @Test fun null_notAvoided() = assertFalse(AvfHostQuirks.autoAvoidsAvf(null))
    @Test fun blank_notAvoided() = assertFalse(AvfHostQuirks.autoAvoidsAvf("  "))
}
