package com.joeblau.flashpaper.feature.groups

import android.database.MatrixCursor
import android.provider.ContactsContract.CommonDataKinds.Phone
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class DeviceContactCursorTest {
    @Test
    fun readsEveryPhoneRowBeyondFiveHundredContacts() {
        val cursor = MatrixCursor(
            arrayOf(Phone.CONTACT_ID, Phone.DISPLAY_NAME_PRIMARY, Phone.NUMBER, Phone.PHOTO_THUMBNAIL_URI),
        )
        for (index in 1..750) {
            val name = if (index == 701) "Beyond Five Hundred" else "Contact $index"
            cursor.addRow(arrayOf("contact-$index", name, "555-${index.toString().padStart(4, '0')}", null))
            // A second number for the same contact must not create a duplicate entry.
            if (index % 100 == 0) cursor.addRow(arrayOf("contact-$index", name, "555-9999", null))
        }
        cursor.addRow(arrayOf("", "No ID", "555-0000", null))
        cursor.addRow(arrayOf("contact-blank", "  ", "555-0001", null))

        val contacts = cursor.use(::readDeviceContacts)

        assertEquals(750, contacts.size)
        assertEquals((1..750).map { "contact-$it" }, contacts.map { it.id })
        val beyond = contacts.single { it.id == "contact-701" }
        assertEquals("Beyond Five Hundred", beyond.displayName)
        assertEquals("555-0701", beyond.detail)
        assertEquals("555-0700", contacts.single { it.id == "contact-700" }.detail)
        assertEquals(
            listOf("contact-701"),
            ContactSearchFilter.filterDeviceContacts(contacts, "beyond").map { it.id },
        )
    }
}
