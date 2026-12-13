package com.morningblocker.blocking

import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactMethod
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeBridgeTest {
    @Test fun `native runtime commands accept only a promise`() {
        for (name in listOf("getRuntimeSnapshot", "requestEmergencyAccess", "confirmEmergencyAccess", "cancelEmergencyAccess")) {
            val method = BlockingModule::class.java.methods.singleOrNull {
                it.name == name && it.parameterTypes.contentEquals(arrayOf(Promise::class.java))
            }
            assertNotNull("Missing native runtime operation $name", method)
            assertTrue("Runtime operation $name is not exported to React Native", method!!.isAnnotationPresent(ReactMethod::class.java))
        }
    }
}
