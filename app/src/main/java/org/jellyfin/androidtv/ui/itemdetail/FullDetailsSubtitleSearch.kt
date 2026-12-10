package org.jellyfin.androidtv.ui.itemdetail

import android.app.AlertDialog
import android.content.Context
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.auth.repository.UserRepository
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.ApiClientException
import org.jellyfin.sdk.api.client.extensions.subtitleApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.RemoteSubtitleInfo
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.util.Locale

/**
 * Fork feature: search and download subtitles from the server's subtitle providers
 * (Open Subtitles, subbuzz, ...) straight from the details screen, like "Edit subtitles" in the web client.
 *
 * Flow: load the item's current subtitles -> pick a language (showing what is already there)
 * -> search (with a progress dialog) -> pick a result (with the existing ones in the title) -> download.
 */

private val subtitleSearchItemTypes = setOf(BaseItemKind.MOVIE, BaseItemKind.EPISODE, BaseItemKind.VIDEO, BaseItemKind.MUSIC_VIDEO)

/** Languages offered in the picker: search code -> codes the server may use for existing streams. */
private data class SubtitleLanguage(val label: String, val searchCode: String, val streamCodes: Set<String>)

/** Whether the subtitle search button should be shown for this item and the current user. */
fun FullDetailsFragment.canSearchSubtitles(item: BaseItemDto): Boolean {
	if (item.type !in subtitleSearchItemTypes) return false
	val userRepository by inject<UserRepository>()
	val policy = userRepository.currentUser.value?.policy ?: return false
	return policy.isAdministrator || policy.enableSubtitleManagement
}

/** A simple non-dismissable dialog with a spinner and a cancel button. */
private fun Context.showProgressDialog(message: String, onCancel: () -> Unit): AlertDialog {
	val padding = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 24f, resources.displayMetrics).toInt()
	val layout = LinearLayout(this).apply {
		orientation = LinearLayout.HORIZONTAL
		gravity = Gravity.CENTER_VERTICAL
		setPadding(padding, padding, padding, padding)
		addView(ProgressBar(context).apply { isIndeterminate = true })
		addView(TextView(context).apply {
			text = message
			textSize = 18f
			setPadding(padding, 0, 0, 0)
		})
	}

	return AlertDialog.Builder(this)
		.setView(layout)
		.setCancelable(false)
		.setNegativeButton(R.string.lbl_cancel) { _, _ -> onCancel() }
		.show()
}

/** Runs [block] while showing a progress dialog; errors show [errorMessage], cancel aborts the job. */
private fun FullDetailsFragment.withProgress(
	message: String,
	errorMessage: Int,
	block: suspend () -> Unit,
) {
	var job: Job? = null
	val dialog = requireContext().showProgressDialog(message) { job?.cancel() }

	job = lifecycleScope.launch {
		try {
			block()
		} catch (error: CancellationException) {
			throw error
		} catch (error: ApiClientException) {
			Timber.e(error, "Subtitle action failed")
			if (isAdded) Toast.makeText(requireContext(), errorMessage, Toast.LENGTH_LONG).show()
		} finally {
			dialog.dismiss()
		}
	}
}

private fun languageName(code: String?): String? {
	if (code.isNullOrBlank()) return null
	val normalized = when (code.lowercase()) {
		"dut" -> "nld"
		"ger" -> "deu"
		"fre" -> "fra"
		else -> code.lowercase()
	}
	return Locale(normalized).getDisplayLanguage(Locale.getDefault())
		.takeIf { it.isNotBlank() && !it.equals(normalized, ignoreCase = true) }
		?.replaceFirstChar { it.titlecase(Locale.getDefault()) }
		?: code
}

private fun FullDetailsFragment.describeStream(stream: MediaStream): String = buildList {
	add(languageName(stream.language) ?: getString(R.string.subtitle_search_unknown_language))
	stream.codec?.let { add(it.uppercase()) }
	add(getString(if (stream.isExternal) R.string.subtitle_search_external else R.string.subtitle_search_embedded))
	if (stream.isForced) add("forced")
	if (stream.isHearingImpaired) add("SDH")
}.joinToString(" · ")

/** Step 1: load the current subtitles of the item, then show the language picker. */
fun FullDetailsFragment.showSubtitleSearch() {
	val item = mBaseItem ?: return
	val api by inject<ApiClient>()

	withProgress(getString(R.string.subtitle_search_loading), R.string.subtitle_search_failed) {
		val freshItem = withContext(Dispatchers.IO) { api.userLibraryApi.getItem(item.id).content }
		val existing = freshItem.mediaStreams.orEmpty().filter { it.type == MediaStreamType.SUBTITLE }
		if (isAdded) showLanguagePicker(item, existing)
	}
}

private fun FullDetailsFragment.showLanguagePicker(item: BaseItemDto, existing: List<MediaStream>) {
	val languages = listOf(
		SubtitleLanguage(getString(R.string.subtitle_search_language_dutch), "dut", setOf("dut", "nld", "nl")),
		SubtitleLanguage(getString(R.string.subtitle_search_language_english), "eng", setOf("eng", "en")),
	)

	val labels = languages.map { language ->
		val present = existing.filter { it.language?.lowercase() in language.streamCodes }
		val status = if (present.isEmpty()) getString(R.string.subtitle_search_existing_none)
		else getString(R.string.subtitle_search_existing, present.joinToString(", ") { describeStream(it) })
		"${language.label}\n$status"
	}.toTypedArray()

	AlertDialog.Builder(requireContext())
		.setTitle(R.string.subtitle_search_choose_language)
		.setItems(labels) { _, which ->
			val language = languages[which]
			val present = existing.filter { it.language?.lowercase() in language.streamCodes }
			searchSubtitles(item, language, present)
		}
		.setNegativeButton(R.string.lbl_cancel, null)
		.show()
}

/** Step 2: ask the server to search all enabled subtitle providers. */
private fun FullDetailsFragment.searchSubtitles(item: BaseItemDto, language: SubtitleLanguage, present: List<MediaStream>) {
	val api by inject<ApiClient>()

	withProgress(getString(R.string.subtitle_search_searching), R.string.subtitle_search_failed) {
		val results = withContext(Dispatchers.IO) {
			api.subtitleApi.searchRemoteSubtitles(item.id, language.searchCode).content
		}

		if (!isAdded) return@withProgress
		if (results.isEmpty()) {
			Toast.makeText(requireContext(), R.string.subtitle_search_no_results, Toast.LENGTH_LONG).show()
			return@withProgress
		}

		// Best matches first: file hash match, then most downloaded
		val sorted = results.sortedWith(
			compareByDescending<RemoteSubtitleInfo> { it.isHashMatch == true }
				.thenByDescending { it.downloadCount ?: 0 }
		)
		showSubtitleResults(item, sorted, present)
	}
}

private fun RemoteSubtitleInfo.label(): String {
	val details = buildList {
		providerName?.let(::add)
		frameRate?.takeIf { it > 0 }?.let { add(String.format(Locale.ROOT, "%.3f fps", it)) }
		downloadCount?.let { add("$it downloads") }
		if (isHashMatch == true) add("hash match")
		if (forced == true) add("forced")
		if (hearingImpaired == true) add("SDH")
		if (machineTranslated == true || aiTranslated == true) add("AI")
	}
	return "${name ?: id}\n${details.joinToString(" · ")}"
}

/** Step 3: show the results (with the subtitles that are already there on top) and download the chosen one. */
private fun FullDetailsFragment.showSubtitleResults(
	item: BaseItemDto,
	results: List<RemoteSubtitleInfo>,
	present: List<MediaStream>,
) {
	val padding = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 20f, resources.displayMetrics).toInt()
	val existingText = if (present.isEmpty()) getString(R.string.subtitle_search_existing_none)
	else getString(R.string.subtitle_search_existing, present.joinToString(", ") { describeStream(it) })

	val title = TextView(requireContext()).apply {
		text = "${getString(R.string.subtitle_search_results)}\n$existingText"
		textSize = 18f
		setPadding(padding, padding, padding, padding / 2)
	}

	AlertDialog.Builder(requireContext())
		.setCustomTitle(title)
		.setItems(results.map { it.label() }.toTypedArray()) { _, which ->
			downloadSubtitle(item, results[which])
		}
		.setNegativeButton(R.string.lbl_cancel, null)
		.show()
}

private fun FullDetailsFragment.downloadSubtitle(item: BaseItemDto, subtitle: RemoteSubtitleInfo) {
	val api by inject<ApiClient>()
	val subtitleId = subtitle.id ?: return

	withProgress(getString(R.string.subtitle_search_downloading), R.string.subtitle_search_download_failed) {
		withContext(Dispatchers.IO) {
			api.subtitleApi.downloadRemoteSubtitles(item.id, subtitleId)
		}
		if (isAdded) Toast.makeText(requireContext(), R.string.subtitle_search_downloaded, Toast.LENGTH_LONG).show()
	}
}
