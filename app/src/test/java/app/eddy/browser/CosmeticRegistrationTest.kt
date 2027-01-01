package app.eddy.browser

import app.eddy.browser.browser.mayRegisterCosmeticFor
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A history move prepares the host it lands on before the move happens, and a rule set that arrives in
 * between must not replace that preparation with the script of the page still on screen - while a plain
 * repaint has to keep the registration in step, or a reload would show the empty slots again.
 */
class CosmeticRegistrationTest {

    @Test fun registersWhenNothingIsRegistered() {
        assertTrue(mayRegisterCosmeticFor(null, "golem.de"))
        // An empty key is what a preparation left behind when blocking is off for the page.
        assertTrue(mayRegisterCosmeticFor("", "golem.de"))
    }

    @Test fun registersForTheHostItAlreadyServes() {
        assertTrue(mayRegisterCosmeticFor("golem.de@4", "golem.de"))
    }

    @Test fun keepsAPreparedTargetForAnotherHost() {
        assertFalse(mayRegisterCosmeticFor("heise.de@4", "golem.de"))
    }
}
