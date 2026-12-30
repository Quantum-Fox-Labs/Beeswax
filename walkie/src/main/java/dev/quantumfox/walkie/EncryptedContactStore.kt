package dev.quantumfox.walkie

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import dev.quantumfox.walkie.core.Contact
import dev.quantumfox.walkie.core.ContactStore
import java.io.File

/**
 * Contacts in one file, sealed with a key that lives in the phone's keystore and cannot
 * be copied off it. Kept out of backups, where it could not be opened anyway.
 */
internal class EncryptedContactStore(context: Context) : ContactStore {

    private val dir = File(context.noBackupFilesDir, "walkie").apply { mkdirs() }
    private val plainName = File(dir, "contacts")
    private val file = AtomicFile(plainName)
    private val key = KeystoreKey("walkie-contacts")

    /** After [load] also: it could be read. One that could not has been set aside. */
    val exists get() = plainName.exists() || File(dir, "contacts.bak").exists()

    override fun load(): List<Contact> {
        if (exists) try {
            return open(file.readFully())
        } catch (e: UnreadableException) {
            Log.e(TAG, "Saved contacts could not be opened: ${e.message}")
            setAside(plainName)
        }
        // Earlier versions set the file aside at any error, also one that was over a second
        // later. It may well open now, and nobody has been added since.
        for (old in wereSetAside(plainName)) {
            val contacts = try { open(old.readBytes()) } catch (_: UnreadableException) { continue }
            if (contacts.isEmpty()) continue
            Log.i(TAG, "Contacts set aside earlier can be opened again")
            old.renameTo(plainName)
            return contacts
        }
        return emptyList()
    }

    private fun open(bytes: ByteArray): List<Contact> {
        val text = String(key.open(bytes), Charsets.UTF_8)
        return try { Contact.listFromJson(text) } catch (e: Exception) { throw UnreadableException(e.javaClass.simpleName) }
    }

    override fun save(contacts: List<Contact>) {
        val text = Contact.listToJson(contacts).toByteArray(Charsets.UTF_8)
        file.replace(key.seal(text, replacing = exists || wereSetAside(plainName).isNotEmpty()))
    }

    private companion object { const val TAG = "QFWalkie" }
}
