package dev.pdfviewer

import android.app.Activity
import android.content.DialogInterface
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout

/** Asks for a page number (0-based in code, 1-based on screen). */
fun Activity.askPage(current: Int, count: Int, go: (Int) -> Unit) {
    val field = inputField(getString(R.string.page_range_hint, count), InputType.TYPE_CLASS_NUMBER, "${current + 1}")
    val dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.go_to_page).setView(field)
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(R.string.go, null)
        .create()
    dialog.showWithInput(field) {
        val page = field.editText?.text.toString().toIntOrNull()
        if (page != null && page in 1..count) go(page - 1) else null.also { field.error = getString(R.string.page_range_hint, count) }
    }
}

/** Asks which pages to share or save. */
fun Activity.askPages(current: Int, count: Int, share: (List<Int>) -> Unit, save: (List<Int>) -> Unit) {
    val field = inputField(getString(R.string.pages_hint, count), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, "${current + 1}")
    fun pages() = PdfFile.parsePages(field.editText?.text.toString(), count)
    val dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.some_pages).setView(field)
        .setNeutralButton(android.R.string.cancel, null)
        .setNegativeButton(R.string.save, null)
        .setPositiveButton(R.string.share, null)
        .create()
    fun run(action: (List<Int>) -> Unit) = pages()?.let(action) ?: null.also { field.error = getString(R.string.pages_error, count) }
    dialog.showWithInput(field) { run(share) }
    dialog.getButton(DialogInterface.BUTTON_NEGATIVE).setOnClickListener { if (run(save) != null) dialog.dismiss() }
}

/** Shows the table of contents, scrolled to the chapter being read. */
fun Activity.showContents(items: List<PdfFile.OutlineItem>, current: Int, go: (Int) -> Unit) {
    val step = (16 * resources.displayMetrics.density).toInt()
    val adapter = object : ArrayAdapter<PdfFile.OutlineItem>(this, R.layout.contents_item, R.id.name, items) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(context).inflate(R.layout.contents_item, parent, false)
            val item = items[position]
            view.setPaddingRelative(step + step * item.level.coerceAtMost(6), view.paddingTop, view.paddingEnd, view.paddingBottom)
            view.findViewById<TextView>(R.id.name).text = item.title
            view.findViewById<TextView>(R.id.details).text = "${item.page + 1}"
            return view
        }
    }
    val dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.contents).setAdapter(adapter) { _, i -> go(items[i].page) }.create()
    dialog.show()
    dialog.listView.setSelection((items.indexOfLast { it.page <= current } - 2).coerceAtLeast(0))
}

private fun Activity.inputField(hint: String, type: Int, text: String) =
    (layoutInflater.inflate(R.layout.input, null) as TextInputLayout).also { field ->
        field.hint = hint
        field.editText!!.apply {
            inputType = type
            imeOptions = EditorInfo.IME_ACTION_DONE
            setText(text)
            selectAll()
            doAfterTextChanged { field.error = null }
        }
    }

/** Shows the dialog with the keyboard open. It stays open as long as [accept] returns null. */
private fun AlertDialog.showWithInput(field: TextInputLayout, accept: () -> Any?) {
    window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    show()
    val submit = { if (accept() != null) dismiss() }
    getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener { submit() }
    field.editText!!.setOnEditorActionListener { _, _, _ -> submit(); true }
    field.editText!!.requestFocus()
}
