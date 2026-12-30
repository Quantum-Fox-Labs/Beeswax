package dev.quantumfox.walkie.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts

// Android's own questions about files, for the conversations and the vault.

/** Only places on the phone itself: nothing goes into a cloud, or comes out of one, by mistake. */
private fun Intent.onThisPhone() = addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_LOCAL_ONLY, true)

/** Android's own list of what is on the phone, which hands over the chosen ones and nothing else, so it takes no permission. */
internal object ChooseFiles : ActivityResultContracts.OpenMultipleDocuments() {
    override fun createIntent(context: Context, input: Array<String>) = super.createIntent(context, input).onThisPhone()
}

/** The same for one. */
internal object ChooseFile : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>) = super.createIntent(context, input).onThisPhone()
}

/** Where a copy with this name, of this kind, is to go. */
internal object ChoosePlace : ActivityResultContract<Pair<String, String>, Uri?>() {
    override fun createIntent(context: Context, input: Pair<String, String>) =
        Intent(Intent.ACTION_CREATE_DOCUMENT).setType(input.second).putExtra(Intent.EXTRA_TITLE, input.first).onThisPhone()
    override fun parseResult(resultCode: Int, intent: Intent?) = intent?.data.takeIf { resultCode == Activity.RESULT_OK }
}
