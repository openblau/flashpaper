package com.joeblau.flashpaper.core.design

import android.content.Context
import android.content.ContextWrapper
import android.view.View
import android.view.Window
import androidx.core.view.WindowInsetsControllerCompat
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class Pack5DesignInvariantsTest {

    @Test
    fun findActivityHandlesNullBaseContextAndCyclesWithoutThrowingOrHanging() {
        val nullBase = ContextWrapper(null)
        assertNull(nullBase.findActivity())

        // Self-cyclic ContextWrapper
        val selfCycle = object : ContextWrapper(null) {
            override fun getBaseContext(): Context = this
        }
        assertNull(selfCycle.findActivity())

        // Two-node mutual cycle A -> B -> A
        var nodeB: Context? = null
        val nodeA = object : ContextWrapper(null) {
            override fun getBaseContext(): Context? = nodeB
        }
        nodeB = object : ContextWrapper(nodeA) {}
        assertNull(nodeA.findActivity())
    }

    @Test
    fun systemBarIconRequestsHoldsNoStrongReferenceToWindowViewOrInsetsController() {
        val forbiddenTypes = setOf(
            Window::class.java,
            View::class.java,
            WindowInsetsControllerCompat::class.java,
        )
        for (field in SystemBarIconRequests::class.java.declaredFields) {
            for (forbidden in forbiddenTypes) {
                assertFalse(
                    "SystemBarIconRequests.${field.name} must not strongly retain ${forbidden.simpleName} inside WeakHashMap value",
                    forbidden.isAssignableFrom(field.type),
                )
            }
        }
    }
}
