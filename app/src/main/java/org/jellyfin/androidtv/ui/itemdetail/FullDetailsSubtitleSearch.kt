package org.jellyfin.androidtv.ui.itemdetail

import android.app.AlertDialog
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.auth.repository.UserRepository
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.ApiClientException
import org.jellyfin.sdk.api.client.extensions.subtitleApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.RemoteSubtitleInfo
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.util.Locale

/**
 * Fork feature: search and download subtitles from the server's subtitle providers
 * (Open Subtitles, subbuzz, ...) straight from the details screen, like "Edit subtitles" in the web client.
 */

private val subtitleSearchItemTypes = setOf(BaseItemKind.MOVIE, BaseItemKind.EPISODE, BaseItemKind.VIDEO, BaseItemKind.MUSIC_VIDEO)

/** Whether the subtitle search button should be shown for this item and the current user. */
fun FullDetailsFragment.canSearchSubtitles(item: BaseItemDto): Boolean {
	if (item.type !in subtitleSearchItemTypes) return false
	val userRepository by inject<UserRepository>()
	val policy = userRepository.currentUser.value?.policy ?: return false
	return policy.isAdministrator || policy.enableSubtitleManagement
}

/** Step 1: pick a language. */
fun FullDetailsFragment.showSubtitleSearch() {
	val item = mBaseItem ?: return
	val languages = listOf(
		getString(R.string.subtitle_search_language_dutch) to "dut",
		getString(R.string.subtitle_search_language_english) to "eng",
	)

	AlertDialog.Builder(requireContext())
		.setTitle(R.string.subtitle_search_choose_language)
		.setItems(languages.map { it.first }.toTypedArray()) { _, which ->
			searchSubtitles(item, languages[which].second)
		}
		.setNegativeButton(R.string.lbl_cancel, null)
		.show()
}

/** Step 2: ask the server to search all enabled subtitle providers. */
private fun FullDetailsFragment.searchSubtitles(item: BaseItemDto, language: String) {
	val api by inject<ApiClient>()
	Toast.makeText(requireContext(), R.string.subtitle_search_searching, Toast.LENGTH_SHORT).show()

	lifecycleScope.launch {
		val results = try {
			withContext(Dispatchers.IO) {
				api.subtitleApi.searchRemoteSubtitles(item.id, language).content
			}
		} catch (error: ApiClientException) {
			Timber.e(error, "Subtitle search failed for ${item.name}")
			Toast.makeText(requireContext(), R.string.subtitle_search_failed, Toast.LENGTH_LONG).show()
			return@launch
		}

		if (!isAdded) return@launch
		if (results.isEmpty()) {
			Toast.makeText(requireContext(), R.string.subtitle_search_no_results, Toast.LENGTH_LONG).show()
			return@launch
		}

		// Best matches first: file hash match, then most downloaded
		val sorted = results.sortedWith(
			compareByDescending<RemoteSubtitleInfo> { it.isHashMatch == true }
				.thenByDescending { it.downloadCount ?: 0 }
		)
		showSubtitleResults(item, sorted)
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

/** Step 3: show the results and download the chosen one. */
private fun FullDetailsFragment.showSubtitleResults(item: BaseItemDto, results: List<RemoteSubtitleInfo>) {
	AlertDialog.Builder(requireContext())
		.setTitle(R.string.subtitle_search_results)
		.setItems(results.map { it.label() }.toTypedArray()) { _, which ->
			downloadSubtitle(item, results[which])
		}
		.setNegativeButton(R.string.lbl_cancel, null)
		.show()
}

private fun FullDetailsFragment.downloadSubtitle(item: BaseItemDto, subtitle: RemoteSubtitleInfo) {
	val api by inject<ApiClient>()
	val subtitleId = subtitle.id ?: return

	lifecycleScope.launch {
		try {
			withContext(Dispatchers.IO) {
				api.subtitleApi.downloadRemoteSubtitles(item.id, subtitleId)
			}
		} catch (error: ApiClientException) {
			Timber.e(error, "Subtitle download failed for ${item.name}")
			Toast.makeText(requireContext(), R.string.subtitle_search_download_failed, Toast.LENGTH_LONG).show()
			return@launch
		}

		Toast.makeText(requireContext(), R.string.subtitle_search_downloaded, Toast.LENGTH_LONG).show()
	}
}
