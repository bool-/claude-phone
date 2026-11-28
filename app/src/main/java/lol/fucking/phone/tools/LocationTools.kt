package lol.fucking.phone.tools

import android.Manifest
import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.CancellationSignal
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import lol.fucking.phone.core.RichCard
import lol.fucking.phone.core.ToolContext
import lol.fucking.phone.core.ToolResult
import lol.fucking.phone.core.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.roundToInt

// ---------------------------------------------------------------------------------------------
// Device location and geocoding
// ---------------------------------------------------------------------------------------------

private const val LOCATION_OFF =
    "Location is turned off on the phone. Tell the user, or turn it on with location_services if they ask."

internal object DeviceLocation {
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "location").apply { isDaemon = true } }

    fun hasPermission(context: Context) =
        context.hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ||
            context.hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)

    fun isEnabled(context: Context) =
        context.getSystemService(LocationManager::class.java)?.isLocationEnabled == true

    /** A fix no older than [maxAgeMs] if one is cached, else a fresh one (up to [timeoutMs]). */
    suspend fun current(context: Context, maxAgeMs: Long, timeoutMs: Long = 8_000): Location? {
        val lm = context.getSystemService(LocationManager::class.java) ?: return null
        val providers = buildList {
            if (lm.hasProvider(LocationManager.FUSED_PROVIDER)) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            if (context.hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) add(LocationManager.GPS_PROVIDER)
        }.filter { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }
        val now = SystemClock.elapsedRealtimeNanos()
        val cached = providers.mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }
            .filter { (now - it.elapsedRealtimeNanos) / 1_000_000 <= maxAgeMs }
            .minByOrNull { it.accuracy }
        if (cached != null) return cached
        val provider = providers.firstOrNull() ?: return null
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val signal = CancellationSignal()
                val done = AtomicBoolean(false)
                cont.invokeOnCancellation { runCatching { signal.cancel() } }
                try {
                    lm.getCurrentLocation(provider, signal, executor) { loc ->
                        if (done.compareAndSet(false, true) && cont.isActive) cont.resume(loc)
                    }
                } catch (e: Exception) {
                    if (done.compareAndSet(false, true) && cont.isActive) cont.resume(null)
                }
            }
        } ?: providers.mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }.maxByOrNull { it.time }
    }

    /** Address for coordinates, via the phone's geocoder. Null when unavailable. */
    suspend fun reverse(context: Context, lat: Double, lon: Double): Address? {
        if (!Geocoder.isPresent()) return null
        val geocoder = Geocoder(context, Locale.getDefault())
        return withTimeoutOrNull(6_000) {
            suspendCancellableCoroutine { cont ->
                val done = AtomicBoolean(false)
                fun finish(a: Address?) { if (done.compareAndSet(false, true) && cont.isActive) cont.resume(a) }
                try {
                    geocoder.getFromLocation(lat, lon, 1, object : Geocoder.GeocodeListener {
                        override fun onGeocode(addresses: MutableList<Address>) = finish(addresses.firstOrNull())
                        override fun onError(errorMessage: String?) = finish(null)
                    })
                } catch (e: Exception) {
                    finish(null)
                }
            }
        }
    }

    /** First place matching [name] via the phone's geocoder. */
    suspend fun forward(context: Context, name: String): Address? {
        if (!Geocoder.isPresent()) return null
        val geocoder = Geocoder(context, Locale.getDefault())
        return withTimeoutOrNull(6_000) {
            suspendCancellableCoroutine { cont ->
                val done = AtomicBoolean(false)
                fun finish(a: Address?) { if (done.compareAndSet(false, true) && cont.isActive) cont.resume(a) }
                try {
                    geocoder.getFromLocationName(name, 1, object : Geocoder.GeocodeListener {
                        override fun onGeocode(addresses: MutableList<Address>) =
                            finish(addresses.firstOrNull { it.hasLatitude() && it.hasLongitude() })
                        override fun onError(errorMessage: String?) = finish(null)
                    })
                } catch (e: Exception) {
                    finish(null)
                }
            }
        }
    }

    /** "Austin, Texas" style name for a place. */
    fun placeName(a: Address): String? {
        val city = a.locality ?: a.subAdminArea ?: a.featureName?.takeUnless { it.any(Char::isDigit) }
        val region = a.adminArea ?: a.countryName
        return listOfNotNull(city, region).distinct().joinToString(", ").ifEmpty { null }
    }
}

// ---------------------------------------------------------------------------------------------
// where_am_i
// ---------------------------------------------------------------------------------------------

internal class WhereAmITool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "where_am_i",
        description = "Finds the phone's current location and the nearest street address (\"where am " +
            "I?\", \"what town is this?\", \"what's my address?\"). Say it the way a person would: the " +
            "street and town, not coordinates or zip codes unless asked.",
        inputSchema = Schema.obj(),
    )

    override fun permissionsFor(input: JSONObject) =
        if (DeviceLocation.hasPermission(app)) emptyList() else listOf(Manifest.permission.ACCESS_COARSE_LOCATION)

    override fun chipFor(input: JSONObject) = "Finding your location…"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val context = ctx.context
        if (!DeviceLocation.isEnabled(context)) return fail(LOCATION_OFF, "Location is off")
        val loc = DeviceLocation.current(context, maxAgeMs = 60_000)
            ?: return fail("Couldn't get a location fix right now. Tell the user to try again in a moment.", "No location fix")
        val address = DeviceLocation.reverse(context, loc.latitude, loc.longitude)
        val accuracy = if (loc.hasAccuracy()) " (accurate to about ${loc.accuracy.roundToInt()} meters)" else ""
        if (address == null) {
            return ok(
                String.format(Locale.ROOT, "Coordinates %.5f, %.5f%s. No street address is available for this spot.",
                    loc.latitude, loc.longitude, accuracy),
                "Location found",
            )
        }
        val line = (0..address.maxAddressLineIndex).mapNotNull { address.getAddressLine(it) }.joinToString(", ")
            .ifEmpty { listOfNotNull(address.thoroughfare, DeviceLocation.placeName(address)).joinToString(", ") }
        val place = DeviceLocation.placeName(address)
        return ok("Near $line$accuracy.", place?.let { "Near $it" } ?: "Location found")
    }
}

// ---------------------------------------------------------------------------------------------
// weather (Open-Meteo: free, no key)
// ---------------------------------------------------------------------------------------------

internal class WeatherTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "weather",
        description = "Current weather and the daily forecast (up to 7 days) for the user's current " +
            "location or a named place. For \"tomorrow\" pass days 2 and talk about tomorrow; for \"this " +
            "weekend\" pass enough days to reach it. Answer only what was asked, in a sentence or two " +
            "(\"Sixty-two and sunny, high of sixty-eight.\"); temperatures come in the units the user uses.",
        inputSchema = Schema.obj(
            "location" to Schema.string("A city, town or place, only if the user named one. Omit for where they are."),
            "days" to Schema.integer("Days of forecast including today, 1 to 7. Default 1.", 1, 7),
        ),
    )

    override fun permissionsFor(input: JSONObject) =
        if (input.str("location") != null || DeviceLocation.hasPermission(app)) emptyList()
        else listOf(Manifest.permission.ACCESS_COARSE_LOCATION)

    override fun chipFor(input: JSONObject) =
        input.str("location")?.let { "Checking the weather in $it…" } ?: "Checking the weather…"

    private data class Place(val lat: Double, val lon: Double, val name: String?)

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val context = ctx.context
        val days = (input.int("days") ?: 1).coerceIn(1, 7)
        val named = input.str("location")
        val place = if (named != null) {
            geocode(context, named) ?: return fail("Couldn't find a place called \"$named\". Ask the user where they meant.", "Unknown place")
        } else {
            if (!DeviceLocation.isEnabled(context)) {
                return fail("Location is off, so I don't know where the user is. Ask which city, or turn on location_services if they want.", "Location is off")
            }
            val loc = DeviceLocation.current(context, maxAgeMs = 30 * 60_000L)
                ?: return fail("Couldn't get the phone's location. Ask the user which city.", "No location fix")
            Place(loc.latitude, loc.longitude, DeviceLocation.reverse(context, loc.latitude, loc.longitude)?.let(DeviceLocation::placeName))
        }

        val imperial = Locale.getDefault().country.uppercase(Locale.ROOT) in setOf("US", "LR", "MM")
        val url = buildString {
            append("https://api.open-meteo.com/v1/forecast?")
            append(String.format(Locale.ROOT, "latitude=%.3f&longitude=%.3f", place.lat, place.lon))
            append("&current=temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,wind_speed_10m,is_day")
            append("&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max")
            append("&hourly=precipitation_probability,temperature_2m&forecast_hours=13")
            append("&timezone=auto&forecast_days=").append(days)
            if (imperial) append("&temperature_unit=fahrenheit&wind_speed_unit=mph&precipitation_unit=inch")
        }
        val json = httpJson(url) ?: return fail("The weather service didn't answer. Tell the user to try again in a bit.", "Weather unavailable")
        val tUnit = if (imperial) "°F" else "°C"
        val wUnit = if (imperial) "mph" else "km/h"

        val text = buildString {
            append("Weather").append(place.name?.let { " for $it" } ?: " here").append(". ")
            json.optJSONObject("current")?.let { c ->
                val temp = c.optDouble("temperature_2m").roundToInt()
                val feels = c.optDouble("apparent_temperature").roundToInt()
                append("Now: $temp$tUnit")
                if (feels != temp) append(", feels like $feels")
                append(", ${describeCode(c.optInt("weather_code", -1), c.optInt("is_day", 1) == 1)}")
                append(", wind ${c.optDouble("wind_speed_10m").roundToInt()} $wUnit")
                append(", humidity ${c.optInt("relative_humidity_2m")}%. ")
            }
            rainSoon(json.optJSONObject("hourly"))?.let { append(it).append(' ') }
            json.optJSONObject("daily")?.let { d ->
                val dates = d.optJSONArray("time") ?: JSONArray()
                val today = LocalDate.now()
                for (i in 0 until dates.length()) {
                    val date = runCatching { LocalDate.parse(dates.getString(i)) }.getOrNull() ?: continue
                    val dayName = TimeFmt.day(date, today).replaceFirstChar { it.uppercase() }
                    val hi = d.optJSONArray("temperature_2m_max")?.optDouble(i)?.roundToInt()
                    val lo = d.optJSONArray("temperature_2m_min")?.optDouble(i)?.roundToInt()
                    val rain = d.optJSONArray("precipitation_probability_max")?.optInt(i, -1) ?: -1
                    append("$dayName: ${describeCode(d.optJSONArray("weather_code")?.optInt(i, -1) ?: -1, true)}")
                    if (hi != null) append(", high $hi")
                    if (lo != null) append(", low $lo")
                    if (rain >= 0) append(", $rain% chance of rain")
                    append(". ")
                }
            }
        }.trim()
        return ok(text, place.name?.let { "Weather in ${it.substringBefore(',')}" } ?: "Weather")
            .copy(card = weatherCard(json, place.name, days))
    }

    /** The card: the day asked about (today, or the last day for "tomorrow"), with hours for today. */
    private fun weatherCard(json: JSONObject, placeName: String?, days: Int): RichCard.Weather? = runCatching {
        val d = json.optJSONObject("daily") ?: return null
        val i = if (days == 2) 1 else 0
        val date = LocalDate.parse(d.getJSONArray("time").getString(i))
        val today = LocalDate.now()
        val code = d.optJSONArray("weather_code")?.optInt(i, -1) ?: -1
        val current = json.optJSONObject("current")
        val hours = if (i == 0) {
            val h = json.optJSONObject("hourly")
            val times = h?.optJSONArray("time")
            val temps = h?.optJSONArray("temperature_2m")
            val rain = h?.optJSONArray("precipitation_probability")
            (0 until (times?.length() ?: 0) step 3).take(5).mapNotNull { k ->
                val t = runCatching { LocalDateTime.parse(times!!.getString(k)) }.getOrNull() ?: return@mapNotNull null
                val temp = temps?.optDouble(k)?.takeIf { !it.isNaN() }?.roundToInt() ?: return@mapNotNull null
                val hourLabel = if (android.text.format.DateFormat.is24HourFormat(app)) "%02d".format(t.hour)
                    else "${(t.hour + 11) % 12 + 1} ${if (t.hour < 12) "AM" else "PM"}"
                RichCard.Weather.Hour(if (k == 0) "Now" else hourLabel, temp, rain?.optInt(k, -1)?.takeIf { it >= 0 })
            }
        } else emptyList()
        RichCard.Weather(
            place = placeName?.substringBefore(',') ?: "Here",
            day = TimeFmt.day(date, today).replaceFirstChar { it.uppercase() },
            condition = describeCode(code, true).replaceFirstChar { it.uppercase() },
            high = d.optJSONArray("temperature_2m_max")?.optDouble(i)?.takeIf { !it.isNaN() }?.roundToInt(),
            low = d.optJSONArray("temperature_2m_min")?.optDouble(i)?.takeIf { !it.isNaN() }?.roundToInt(),
            now = if (i == 0) current?.optDouble("temperature_2m")?.takeIf { !it.isNaN() }?.roundToInt() else null,
            rainChance = d.optJSONArray("precipitation_probability_max")?.optInt(i, -1)?.takeIf { it >= 0 },
            hours = hours,
        )
    }.getOrNull()

    /** "Rain likely around 3 PM." from the next 12 hours, or null. */
    private fun rainSoon(hourly: JSONObject?): String? {
        val times = hourly?.optJSONArray("time") ?: return null
        val probs = hourly.optJSONArray("precipitation_probability") ?: return null
        for (i in 0 until minOf(times.length(), probs.length())) {
            if (probs.optInt(i, 0) >= 50) {
                val t = runCatching { LocalDateTime.parse(times.getString(i)) }.getOrNull() ?: return null
                return if (i == 0) "Rain is likely right now." else "Rain likely from around ${TimeFmt.clock(app, t.hour, 0)}."
            }
        }
        return null
    }

    private suspend fun geocode(context: Context, name: String): Place? {
        DeviceLocation.forward(context, name)?.let { a ->
            return Place(a.latitude, a.longitude, DeviceLocation.placeName(a) ?: name)
        }
        // Open-Meteo's geocoder matches the place name only; use the rest to pick the right one.
        val head = name.substringBefore(',').trim()
        val rest = name.substringAfter(',', "").trim()
        val json = httpJson("https://geocoding-api.open-meteo.com/v1/search?count=10&language=en&format=json&name=" + Uri.encode(head))
            ?: return null
        val results = json.optJSONArray("results") ?: return null
        var best: JSONObject? = null
        for (i in 0 until results.length()) {
            val r = results.optJSONObject(i) ?: continue
            if (best == null) best = r
            if (rest.isNotEmpty()) {
                val hay = listOf("admin1", "country", "country_code").mapNotNull { r.optString(it).ifEmpty { null } }
                if (hay.any { Fuzzy.score(rest, it) >= 70 }) { best = r; break }
            }
        }
        val b = best ?: return null
        val label = listOfNotNull(b.optString("name").ifEmpty { null }, b.optString("admin1").ifEmpty { null }).joinToString(", ")
        return Place(b.optDouble("latitude"), b.optDouble("longitude"), label.ifEmpty { name })
    }

    private suspend fun httpJson(url: String): JSONObject? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6_000
                readTimeout = 8_000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "ClaudePhone/1.0")
            }
            if (conn.responseCode !in 200..299) return@withContext null
            JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } catch (e: Exception) {
            debugLog("weather http failed: ${e.javaClass.simpleName}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** WMO weather interpretation codes, in words. */
    private fun describeCode(code: Int, day: Boolean): String = when (code) {
        0 -> if (day) "sunny" else "clear"
        1 -> if (day) "mostly sunny" else "mostly clear"
        2 -> "partly cloudy"
        3 -> "cloudy"
        45, 48 -> "foggy"
        51, 53, 55 -> "drizzle"
        56, 57 -> "freezing drizzle"
        61 -> "light rain"
        63 -> "rain"
        65 -> "heavy rain"
        66, 67 -> "freezing rain"
        71 -> "light snow"
        73 -> "snow"
        75 -> "heavy snow"
        77 -> "snow grains"
        80 -> "light showers"
        81 -> "showers"
        82 -> "heavy showers"
        85, 86 -> "snow showers"
        95 -> "thunderstorms"
        96, 99 -> "thunderstorms with hail"
        else -> "weather unknown"
    }
}
