package com.example.smarthelmet.navigation

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.smarthelmet.BuildConfig
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

internal val NavSurface = Color(0xFF0A0A0B)
internal val NavElevated = Color(0xFF171719)
internal val NavMuted = Color(0xFFA1A1AA)
internal val NavAccent = Color(0xFF55D6E5)
internal val NavWarning = Color(0xFFFFB340)

internal class RecentDestinations(context: Context) {
    private val prefs = context.getSharedPreferences("navigation_recents", Context.MODE_PRIVATE)

    fun read(): List<Destination> = runCatching {
        val json = JSONArray(prefs.getString("places", "[]"))
        (0 until minOf(json.length(), 8)).mapNotNull { index ->
            val item = json.getJSONObject(index)
            val coordinate = Coordinate.create(item.optDouble("lat"), item.optDouble("lon")) ?: return@mapNotNull null
            Destination(item.getString("name"), item.optString("address"), coordinate, item.optString("category"))
        }
    }.getOrDefault(emptyList())

    fun record(place: Destination) {
        val places = (listOf(place) + read().filterNot {
            it.name == place.name && it.coordinate.distanceTo(place.coordinate) < 45
        }).take(8)
        val json = JSONArray()
        places.forEach { item ->
            json.put(JSONObject().put("lat", item.coordinate.lat).put("lon", item.coordinate.lon)
                .put("name", item.name).put("address", item.address).put("category", item.category))
        }
        prefs.edit().putString("places", json.toString()).apply()
    }

    fun clear() { prefs.edit().remove("places").apply() }
}

@Composable
internal fun DestinationPill(destination: Destination?, enabled: Boolean, onClick: () -> Unit, modifier: Modifier) {
    Surface(
        onClick = onClick, enabled = enabled, modifier = modifier.height(56.dp),
        shape = CircleShape, color = NavSurface, contentColor = Color.White, shadowElevation = 4.dp
    ) {
        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(if (destination == null) Icons.Default.Search else Icons.Default.Place, null, tint = NavAccent)
            Text(destination?.name ?: "Where to?", fontSize = 17.sp, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (enabled) Color.White else NavMuted)
        }
    }
}

private sealed interface SearchResult {
    data object Recent : SearchResult
    data object Loading : SearchResult
    data class Matches(val places: List<Destination>) : SearchResult
    data class Error(val message: String) : SearchResult
}

@Composable
internal fun DestinationSearch(
    fix: Fix?,
    onDismiss: () -> Unit,
    onSelected: (Destination) -> Unit
) {
    val context = LocalContext.current
    val recents = remember { RecentDestinations(context) }
    var recent by remember { mutableStateOf(recents.read()) }
    var input by rememberSaveable { mutableStateOf("") }
    var submit by remember { mutableIntStateOf(0) }
    val query = input.trim()
    val geocoder = remember { PhotonGeocoder() }
    val latestFix by rememberUpdatedState(fix)
    var result by remember { mutableStateOf<SearchResult>(SearchResult.Recent) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(query, submit) {
        val coordinate = Coordinate.parse(query)
        if (coordinate != null) {
            result = SearchResult.Matches(listOf(Destination("Dropped pin", coordinateLabel(coordinate), coordinate)))
        } else if (query.length < 3) {
            result = SearchResult.Recent
        } else if (BuildConfig.DEBUG && BuildConfig.PHOTON_URL == "https://photon.komoot.io" && submit == 0) {
            // The public demo is for occasional use. Self-hosted builds enable autocomplete.
            result = SearchResult.Recent
        } else {
            result = SearchResult.Loading
            if (submit == 0) delay(340)
            try {
                val places = withContext(Dispatchers.Default) {
                    geocoder.search(query, latestFix?.takeIf { it.usable(android.os.SystemClock.elapsedRealtime()) }?.coordinate)
                }
                result = SearchResult.Matches(places)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                result = SearchResult.Error((failure as? java.io.IOException)?.message ?: "Search is temporarily unavailable.")
            }
        }
    }

    Dialog(onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val keyboard = LocalSoftwareKeyboardController.current
        BackHandler { onDismiss() }
        Column(
            Modifier.fillMaxSize().background(NavSurface).statusBarsPadding().navigationBarsPadding()
                .displayCutoutPadding().imePadding().padding(horizontal = 16.dp)
        ) {
            Spacer(Modifier.height(16.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onDismiss) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to map", tint = Color.White)
                }
                Text("Destination", style = MaterialTheme.typography.titleLarge, color = Color.White,
                    fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(value = input,
                onValueChange = { input = it.take(220); submit = 0; result = SearchResult.Recent },
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
                placeholder = { Text("Address, place or coordinates", color = NavMuted) },
                leadingIcon = { Icon(Icons.Default.Search, null, tint = NavAccent) },
                trailingIcon = {
                    if (input.isNotEmpty()) IconButton(onClick = { input = ""; submit = 0 }) {
                        Icon(Icons.Default.Close, "Clear search")
                    }
                },
                singleLine = true, shape = RoundedCornerShape(24.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submit++; keyboard?.hide() }))
            LaunchedEffect(Unit) {
                focus.requestFocus()
                delay(160)
                keyboard?.show()
            }
            if (BuildConfig.DEBUG && BuildConfig.PHOTON_URL == "https://photon.komoot.io" && query.length >= 3 &&
                Coordinate.parse(query) == null && result == SearchResult.Recent
            ) {
                TextButton(onClick = { submit++; keyboard?.hide() }) { Text("Search OpenStreetMap places") }
            }
            AnimatedContent(result, label = "Destination results") { current ->
                when (current) {
                    SearchResult.Loading -> Column(Modifier.padding(top = 16.dp)) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("Searching places…", Modifier.padding(top = 12.dp), color = NavMuted)
                    }
                    is SearchResult.Error -> Column(Modifier.padding(16.dp)) {
                        Text(current.message, color = NavWarning)
                        TextButton(onClick = { submit++ }) { Text("Retry search") }
                    }
                    else -> {
                        val places = (current as? SearchResult.Matches)?.places ?: recent
                        LazyColumn(contentPadding = PaddingValues(vertical = 12.dp)) {
                            if (current == SearchResult.Recent && query.isEmpty() && places.isNotEmpty()) item {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Text("Recent destinations", color = NavMuted)
                                    TextButton(onClick = { recents.clear(); recent = emptyList() }) { Text("Clear") }
                                }
                            }
                            if (current is SearchResult.Matches && places.isEmpty()) item {
                                Text("No places found. Try a nearby road, landmark or PIN code.",
                                    Modifier.padding(vertical = 16.dp), color = NavMuted)
                            }
                            if (current != SearchResult.Recent || query.isEmpty()) items(places) { place ->
                                Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable {
                                    keyboard?.hide()
                                    recents.record(place)
                                    onSelected(place)
                                }.padding(horizontal = 4.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                    Icon(if (current == SearchResult.Recent) Icons.Default.History else Icons.Default.Place,
                                        null, tint = NavAccent)
                                    Column(Modifier.weight(1f)) {
                                        Text(place.name, color = Color.White, fontWeight = FontWeight.SemiBold,
                                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        val details = listOf(place.category, place.address.ifBlank { coordinateLabel(place.coordinate) })
                                            .filter(String::isNotBlank).joinToString(" · ")
                                        Text(details, color = NavMuted, fontSize = 13.sp,
                                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                HorizontalDivider(color = NavElevated)
                            }
                            item {
                                Text("Place data © OpenStreetMap contributors", Modifier.padding(top = 12.dp),
                                    color = NavMuted, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}
