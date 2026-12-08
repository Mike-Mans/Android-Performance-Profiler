package com.example.profiler

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.json.JSONObject

/** Most matches shown at once; typing narrows the list further. */
private const val MAX_SHOWN = 8

internal data class InstalledPackage(val name: String, val thirdParty: Boolean)

/** Parse the payload of GET /packages. */
internal fun readPackages(payload: JSONObject): List<InstalledPackage> {
    val array = payload.getJSONArray("packages")
    return (0 until array.length()).map { index ->
        val entry = array.getJSONObject(index)
        InstalledPackage(entry.getString("package"), entry.optBoolean("third_party", false))
    }.sortedWith(compareBy({ !it.thirdParty }, { it.name }))
}

/**
 * Target package search box. Matches for the typed text are listed under the field;
 * tapping one fills it. When the list could not be loaded, the field still accepts a
 * typed package name.
 */
@Composable
internal fun PackagePicker(
    value: String,
    onValueChange: (String) -> Unit,
    packages: List<InstalledPackage>?,
    loadError: String?,
    enabled: Boolean,
    onRetry: () -> Unit,
) {
    val query = value.trim()
    val installed = packages?.any { it.name == query }
    // Nothing to list once a full package name is in the field.
    val matches = if (query.isEmpty() || installed != false) emptyList()
        else packages.orEmpty().filter { it.name.contains(query, ignoreCase = true) }

    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text("Target package · type to search") },
        enabled = enabled,
        singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrect = false, keyboardType = KeyboardType.Uri),
        trailingIcon = {
            if (value.isNotEmpty() && enabled) TextButton(onClick = { onValueChange("") }) { Text("✕") }
        },
        supportingText = {
            when {
                loadError != null -> Text("Package list unavailable · type a full package name")
                packages == null -> Text("Loading installed packages…")
                installed == true -> Text("Installed")
                query.isEmpty() -> Text("e.g. youtube, maps, chrome")
                matches.isEmpty() -> Text("No matching packages")
                else -> Text("${matches.size} matching · tap one below")
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
    if (enabled) {
        for (entry in matches.take(MAX_SHOWN)) {
            Text(entry.name, Modifier.fillMaxWidth().clickable { onValueChange(entry.name) }.padding(12.dp))
        }
    }
    if (loadError != null) TextButton(onClick = onRetry, enabled = enabled) { Text("Retry") }
}
