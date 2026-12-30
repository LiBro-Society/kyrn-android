package app.kyrn.feed

import android.content.Context
import app.kyrn.net.RouteController
import app.kyrn.net.RouteMode
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrFilter
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.RelayPool
import kotlinx.coroutines.delay
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

object StarterPacks {
    enum class Region(val dTag: String) {
        GLOBAL("starter-global"),
        EN_GLOBAL("starter-en"),
        SEA("starter-sea"),
        ZH("starter-zh"),
        JA("starter-ja"),
        KO("starter-ko"),
        ES("starter-es"),
        PT("starter-pt"),
        DE("starter-de"),
        FR("starter-fr"),
        AR("starter-ar"),
        SOUTH_ASIA("starter-in"),
        AF("starter-af"),
        LATAM("starter-latam"),
        EU("starter-eu"),
        OC("starter-oc")
    }

    data class ResolvedLocation(
        val countryCode: String?,
        val macroRegion: Region
    ) {
        private val validCountry: String?
            get() = countryCode?.trim()?.takeIf { ISO2.matches(it) }?.lowercase(Locale.ROOT)

        val countryDTag: String?
            get() = validCountry?.let { "starter-cc-$it" }

        val cacheKey: String
            get() = "${countryDTag ?: "none"}|${macroRegion.dTag}"

        fun cacheKey(includeCountry: Boolean): String =
            if (includeCountry) cacheKey else "tor|${macroRegion.dTag}"

        val regionLabels: List<String>
            get() = listOfNotNull(
                validCountry?.let { "cc-$it" },
                macroRegion.dTag.removePrefix("starter-").takeIf { it != "global" },
                "global"
            ).distinct()
    }

    data class ParsedPack(
        val dTag: String,
        val pubkeys: List<String>,
        val createdAt: Int,
        val eventId: String
    )

    private const val PREFS_NAME = "starter_packs"
    private const val KEY_CACHED_REGION = "cached_region"
    private const val KEY_CACHED_PUBKEYS = "cached_pubkeys"
    private const val KEY_CACHED_AT_MS = "cached_at_ms"

    const val FETCH_TIMEOUT_MS = 3_000L
    const val MAX_PACK_ACCOUNTS = 30

    const val PACK_RELAY = "wss://relay.kyrn.app"

    const val PACK_RELAY_FIRST_MS = 1_800L

    const val CACHE_TTL_MS = 12 * 60 * 60 * 1000L
    const val CUSTOM_FOLLOW_THRESHOLD = 3

    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val HEX128 = Regex("^[0-9a-f]{128}$")
    private val ISO2 = Regex("^[A-Za-z]{2}$")

    val CURATOR_PUBKEYS: List<String> = listOf(
        "5983bbb5da1c94d2770c9ee346a4efb89fffa6e26f0db9c7aab299ae1860ed1b"
    )

    val FALLBACK_GLOBAL: List<String> = listOf(
        "71ecabd8b6b33548e075ff01b31568ffda19d0ac2788067d99328c6de4885975",
        "8806372af51515bf4aef807291b96487ea1826c966a5596bca86697b5d8b23bc",
        "813a2cfda49a8801e21bed3c2380e786fa4cad753dd15b1af19a37a815579579",
        "184fa97ad2d8cc1e59ade1a720d6799d9e31567b24d00212e09ab3a391e6dee4",
        "1ebb28301aa1a48248d3723a0ea434bb7d4612ec920fa749583e3f41ce25849f",
        "784097c4d8521468de52e91c0395c08ab1f1d2560b039fe095402ef532245370",
        "7937540697665014c0de0809cdc75f37e900b1091a6b3d812af4178fe672caa9",
        "e85ed75286cb77475776c1007df8c4ff1c9c68eff91c3627347b065c5bf4dc78",
        "cd4b3b84fa02aa8d6a412bbb716f23678ade6ce4ab42cab56f84d9277ec49a6a"
    )

    val FALLBACK_BY_REGION: Map<Region, List<String>> = mapOf(
        Region.SEA to listOf(
            "07907690ce3fec30fb2089eb5a61c147548c244ba85605e713d7991cd4e015f6",
            "16d5d106d420c2b2c799b2c5760171e84877acf42649736de23a2eca6a343134",
            "acd4a94e61471f3d478ae1dffe89040a3e90bdc07d4cfc1a55d25cb255df757a",
            "41b3a7b59a3d95a0e5879bc8481bdbb728505aef54c55fd660cd9f6fde0463d6"
        ),
        Region.JA to listOf(
            "32310997f6b37b6cd60bb15a28e9a14badddfbf0875a7de24c69123a0c1e64cc",
            "0406b1bbbe74fac9d4c4b464ddd236f416682c80cff54ce8096445a9f38dc16e"
        ),
        Region.AR to listOf(
            "849d0e80350302c81f64f65980d2548f2ca95e7a6f0cf48f871f87167708190f"
        )
    )

    private val SEA_LANGUAGES = setOf("ms", "id", "th", "vi", "tl", "fil")
    private val SOUTH_ASIA_LANGUAGES = setOf("hi", "ta", "bn", "ur", "te", "mr", "gu", "kn", "ml", "pa", "si", "ne")

    private val SEA_COUNTRIES = setOf("MY", "SG", "ID", "TH", "VN", "PH", "BN", "KH", "LA", "MM")
    private val ZH_COUNTRIES = setOf("TW", "HK", "MO", "CN")
    private val SOUTH_ASIA_COUNTRIES = setOf("IN", "PK", "BD", "LK", "NP")
    private val ES_COUNTRIES = setOf(
        "ES", "MX", "AR", "CO", "CL", "PE", "VE", "EC", "GT", "CU",
        "BO", "DO", "HN", "PY", "SV", "NI", "CR", "PA", "UY"
    )
    private val PT_COUNTRIES = setOf("BR", "PT", "AO", "MZ")
    private val DE_COUNTRIES = setOf("DE", "AT", "CH")
    private val FR_COUNTRIES = setOf("FR", "BE")
    private val AR_COUNTRIES = setOf(
        "SA", "AE", "EG", "MA", "DZ", "TN", "IQ", "JO", "LB", "KW", "QA", "OM", "BH"
    )

    private val SEA_TIMEZONES = setOf(
        "Asia/Kuala_Lumpur", "Asia/Kuching", "Asia/Singapore", "Asia/Jakarta",
        "Asia/Makassar", "Asia/Jayapura", "Asia/Bangkok", "Asia/Manila",
        "Asia/Ho_Chi_Minh", "Asia/Saigon", "Asia/Brunei", "Asia/Phnom_Penh",
        "Asia/Yangon", "Asia/Rangoon", "Asia/Vientiane"
    )
    private val ZH_TIMEZONES = setOf("Asia/Taipei", "Asia/Hong_Kong", "Asia/Shanghai", "Asia/Macau")
    private val SOUTH_ASIA_TIMEZONES = setOf(
        "Asia/Kolkata", "Asia/Calcutta", "Asia/Karachi", "Asia/Dhaka", "Asia/Colombo", "Asia/Kathmandu"
    )
    private val ES_TIMEZONES = setOf(
        "Europe/Madrid", "America/Mexico_City", "America/Monterrey", "America/Bogota",
        "America/Lima", "America/Santiago", "America/Argentina/Buenos_Aires", "America/Buenos_Aires",
        "America/Caracas", "America/Guayaquil", "America/Guatemala", "America/Havana",
        "America/La_Paz", "America/Santo_Domingo", "America/Montevideo", "America/Panama",
        "America/Costa_Rica", "America/Asuncion", "America/El_Salvador", "America/Managua"
    )
    private val PT_TIMEZONES = setOf(
        "America/Sao_Paulo", "America/Fortaleza", "America/Recife", "America/Belem",
        "America/Manaus", "America/Bahia", "Europe/Lisbon"
    )
    private val DE_TIMEZONES = setOf("Europe/Berlin", "Europe/Vienna", "Europe/Zurich")
    private val FR_TIMEZONES = setOf("Europe/Paris", "Europe/Brussels")
    private val AR_TIMEZONES = setOf(
        "Asia/Riyadh", "Asia/Dubai", "Africa/Cairo", "Africa/Casablanca",
        "Africa/Algiers", "Africa/Tunis", "Asia/Baghdad", "Asia/Amman",
        "Asia/Beirut", "Asia/Kuwait", "Asia/Qatar", "Asia/Muscat", "Asia/Bahrain"
    )

    private val AF_COUNTRIES = setOf(
        "NG", "ZA", "KE", "GH", "ET", "TZ", "UG", "SN", "CM", "CI",
        "RW", "ZW", "SD", "LY", "ER", "AO", "MZ", "EG", "MA", "DZ", "TN"
    )
    private val LATAM_COUNTRIES = setOf(
        "MX", "BR", "AR", "CO", "CL", "PE", "VE", "EC", "UY", "PY",
        "BO", "CR", "PA", "GT", "DO", "CU", "PR", "SV", "HN", "NI",
        "JM", "TT", "BS", "BB", "GY", "SR", "BZ", "HT"
    )
    private val EU_COUNTRIES = setOf(
        "IT", "NL", "SE", "NO", "DK", "FI", "PL", "CZ", "HU", "RO",
        "GR", "UA", "TR", "RU", "BG", "HR", "RS", "SK", "SI", "EE",
        "LV", "LT", "IS", "LU", "CY", "MT", "BY", "MD"
    )
    private val OC_COUNTRIES = setOf("AU", "NZ", "FJ", "PG", "GU", "WS", "TO")

    private val TIMEZONE_TO_COUNTRY: Map<String, String> = mapOf(
        "America/New_York" to "US", "America/Detroit" to "US", "America/Chicago" to "US",
        "America/Denver" to "US", "America/Phoenix" to "US", "America/Los_Angeles" to "US",
        "America/Anchorage" to "US", "Pacific/Honolulu" to "US", "America/Indiana/Indianapolis" to "US",
        "America/Toronto" to "CA", "America/Vancouver" to "CA", "America/Edmonton" to "CA",
        "America/Winnipeg" to "CA", "America/Halifax" to "CA", "America/St_Johns" to "CA",
        "America/Montreal" to "CA",
        "America/Mexico_City" to "MX", "America/Monterrey" to "MX", "America/Tijuana" to "MX",
        "America/Cancun" to "MX", "America/Merida" to "MX", "America/Chihuahua" to "MX",
        "America/Sao_Paulo" to "BR", "America/Fortaleza" to "BR", "America/Recife" to "BR",
        "America/Belem" to "BR", "America/Manaus" to "BR", "America/Bahia" to "BR",
        "America/Cuiaba" to "BR", "America/Porto_Velho" to "BR",
        "America/Argentina/Buenos_Aires" to "AR", "America/Buenos_Aires" to "AR",
        "America/Argentina/Cordoba" to "AR", "America/Argentina/Mendoza" to "AR",
        "America/Bogota" to "CO", "America/Santiago" to "CL", "America/Lima" to "PE",
        "America/Caracas" to "VE", "America/Guayaquil" to "EC", "America/Montevideo" to "UY",
        "America/Asuncion" to "PY", "America/La_Paz" to "BO", "America/Costa_Rica" to "CR",
        "America/Panama" to "PA", "America/Guatemala" to "GT", "America/Santo_Domingo" to "DO",
        "America/Havana" to "CU", "America/Puerto_Rico" to "PR", "America/El_Salvador" to "SV",
        "America/Tegucigalpa" to "HN", "America/Managua" to "NI", "America/Jamaica" to "JM",
        "America/Port_of_Spain" to "TT", "America/Nassau" to "BS", "America/Barbados" to "BB",
        "Europe/London" to "GB", "Europe/Dublin" to "IE", "Europe/Paris" to "FR",
        "Europe/Berlin" to "DE", "Europe/Munich" to "DE", "Europe/Vienna" to "AT",
        "Europe/Zurich" to "CH", "Europe/Madrid" to "ES", "Atlantic/Canary" to "ES",
        "Europe/Lisbon" to "PT", "Atlantic/Azores" to "PT", "Europe/Rome" to "IT",
        "Europe/Amsterdam" to "NL", "Europe/Brussels" to "BE", "Europe/Stockholm" to "SE",
        "Europe/Oslo" to "NO", "Europe/Copenhagen" to "DK", "Europe/Helsinki" to "FI",
        "Europe/Warsaw" to "PL", "Europe/Prague" to "CZ", "Europe/Budapest" to "HU",
        "Europe/Bucharest" to "RO", "Europe/Athens" to "GR", "Europe/Kyiv" to "UA",
        "Europe/Kiev" to "UA", "Europe/Istanbul" to "TR", "Asia/Istanbul" to "TR",
        "Europe/Moscow" to "RU", "Europe/Samara" to "RU", "Asia/Yekaterinburg" to "RU",
        "Asia/Novosibirsk" to "RU", "Asia/Vladivostok" to "RU",
        "Europe/Sofia" to "BG", "Europe/Zagreb" to "HR", "Europe/Belgrade" to "RS",
        "Europe/Bratislava" to "SK", "Europe/Ljubljana" to "SI", "Europe/Tallinn" to "EE",
        "Europe/Riga" to "LV", "Europe/Vilnius" to "LT", "Atlantic/Reykjavik" to "IS",
        "Europe/Luxembourg" to "LU", "Asia/Nicosia" to "CY", "Europe/Malta" to "MT",
        "Africa/Lagos" to "NG", "Africa/Johannesburg" to "ZA", "Africa/Nairobi" to "KE",
        "Africa/Cairo" to "EG", "Africa/Casablanca" to "MA", "Africa/Algiers" to "DZ",
        "Africa/Tunis" to "TN", "Africa/Accra" to "GH", "Africa/Addis_Ababa" to "ET",
        "Africa/Dar_es_Salaam" to "TZ", "Africa/Kampala" to "UG", "Africa/Dakar" to "SN",
        "Africa/Douala" to "CM", "Africa/Abidjan" to "CI", "Africa/Kigali" to "RW",
        "Africa/Harare" to "ZW", "Africa/Khartoum" to "SD", "Africa/Tripoli" to "LY",
        "Africa/Luanda" to "AO", "Africa/Maputo" to "MZ", "Africa/Asmara" to "ER",
        "Africa/Asmera" to "ER",
        "Asia/Riyadh" to "SA", "Asia/Dubai" to "AE", "Asia/Jerusalem" to "IL",
        "Asia/Tel_Aviv" to "IL", "Asia/Amman" to "JO", "Asia/Beirut" to "LB",
        "Asia/Baghdad" to "IQ", "Asia/Kuwait" to "KW", "Asia/Qatar" to "QA",
        "Asia/Muscat" to "OM", "Asia/Bahrain" to "BH",
        "Asia/Kolkata" to "IN", "Asia/Calcutta" to "IN", "Asia/Karachi" to "PK",
        "Asia/Dhaka" to "BD", "Asia/Colombo" to "LK", "Asia/Kathmandu" to "NP",
        "Asia/Katmandu" to "NP",
        "Asia/Tokyo" to "JP", "Asia/Seoul" to "KR", "Asia/Taipei" to "TW",
        "Asia/Hong_Kong" to "HK", "Asia/Macau" to "MO", "Asia/Shanghai" to "CN",
        "Asia/Chongqing" to "CN", "Asia/Harbin" to "CN", "Asia/Urumqi" to "CN",
        "Asia/Manila" to "PH", "Asia/Jakarta" to "ID", "Asia/Pontianak" to "ID",
        "Asia/Makassar" to "ID", "Asia/Ujung_Pandang" to "ID", "Asia/Jayapura" to "ID",
        "Asia/Kuala_Lumpur" to "MY", "Asia/Kuching" to "MY", "Asia/Singapore" to "SG",
        "Asia/Bangkok" to "TH", "Asia/Ho_Chi_Minh" to "VN", "Asia/Saigon" to "VN",
        "Asia/Phnom_Penh" to "KH", "Asia/Vientiane" to "LA", "Asia/Yangon" to "MM",
        "Asia/Rangoon" to "MM", "Asia/Brunei" to "BN",
        "Australia/Sydney" to "AU", "Australia/Melbourne" to "AU", "Australia/Brisbane" to "AU",
        "Australia/Perth" to "AU", "Australia/Adelaide" to "AU", "Australia/Hobart" to "AU",
        "Australia/Darwin" to "AU", "Pacific/Auckland" to "NZ", "Pacific/Chatham" to "NZ",
        "Pacific/Fiji" to "FJ", "Pacific/Port_Moresby" to "PG", "Pacific/Guam" to "GU",
        "Pacific/Apia" to "WS", "Pacific/Tongatapu" to "TO"
    )

    fun resolveLocation(
        language: String,
        country: String,
        timeZoneId: String
    ): ResolvedLocation {
        val lang = language.trim().lowercase(Locale.ROOT)
        val rawCtry = country.trim().uppercase(Locale.ROOT)
        val validatedLocaleCountry = rawCtry.takeIf { ISO2.matches(it) }
        val tz = timeZoneId.trim()

        val resolvedCountry = TIMEZONE_TO_COUNTRY[tz] ?: validatedLocaleCountry

        val macro = resolveMacroRegion(lang, tz, resolvedCountry, validatedLocaleCountry)
        return ResolvedLocation(countryCode = resolvedCountry, macroRegion = macro)
    }

    private fun resolveMacroRegion(
        lang: String,
        tz: String,
        resolvedCountry: String?,
        localeCountry: String?
    ): Region {
        when {
            lang == "ja" -> return Region.JA
            lang == "ko" -> return Region.KO
            lang == "zh" -> return Region.ZH
            lang == "es" -> return Region.ES
            lang == "pt" -> return Region.PT
            lang == "de" -> return Region.DE
            lang == "fr" -> return Region.FR
            lang == "ar" -> return Region.AR
            lang in SEA_LANGUAGES -> return Region.SEA
            lang in SOUTH_ASIA_LANGUAGES -> return Region.SOUTH_ASIA
        }

        when {
            tz == "Asia/Tokyo" -> return Region.JA
            tz == "Asia/Seoul" -> return Region.KO
            tz in ZH_TIMEZONES -> return Region.ZH
            tz in SEA_TIMEZONES -> return Region.SEA
            tz in SOUTH_ASIA_TIMEZONES -> return Region.SOUTH_ASIA
            tz in PT_TIMEZONES -> return Region.PT
            tz in ES_TIMEZONES -> return Region.ES
            tz in DE_TIMEZONES -> return Region.DE
            tz in FR_TIMEZONES -> return Region.FR
            tz in AR_TIMEZONES -> return Region.AR
        }

        val candidates = listOfNotNull(resolvedCountry, localeCountry).distinct()
        for (ctry in candidates) {
            when {
                ctry == "JP" -> return Region.JA
                ctry == "KR" -> return Region.KO
                ctry in ZH_COUNTRIES -> return Region.ZH
                ctry in SEA_COUNTRIES -> return Region.SEA
                ctry in SOUTH_ASIA_COUNTRIES -> return Region.SOUTH_ASIA
                ctry in PT_COUNTRIES -> return Region.PT
                ctry in ES_COUNTRIES -> return Region.ES
                ctry in DE_COUNTRIES -> return Region.DE
                ctry in FR_COUNTRIES -> return Region.FR
                ctry in AR_COUNTRIES -> return Region.AR
                ctry in AF_COUNTRIES -> return Region.AF
                ctry in LATAM_COUNTRIES -> return Region.LATAM
                ctry in EU_COUNTRIES -> return Region.EU
                ctry in OC_COUNTRIES -> return Region.OC
            }
        }

        return Region.EN_GLOBAL
    }

    fun resolveRegion(
        language: String,
        country: String,
        timeZoneId: String
    ): Region = resolveLocation(language, country, timeZoneId).macroRegion

    fun resolveDeviceLocation(): ResolvedLocation {
        val locale = Locale.getDefault()
        val tz = TimeZone.getDefault().id
        return resolveLocation(locale.language, locale.country, tz)
    }

    fun resolveDeviceRegion(): Region = resolveDeviceLocation().macroRegion

    fun dTagsFor(region: Region): List<String> =
        listOf(Region.GLOBAL.dTag, region.dTag).distinct()

    fun dTagsFor(location: ResolvedLocation, includeCountry: Boolean = true): List<String> =
        listOfNotNull(
            if (includeCountry) location.countryDTag else null,
            location.macroRegion.dTag,
            Region.GLOBAL.dTag
        ).distinct()

    fun regionLabelsFor(location: ResolvedLocation, includeCountry: Boolean = true): List<String> =
        if (includeCountry) {
            location.regionLabels
        } else {
            listOfNotNull(
                location.macroRegion.dTag.removePrefix("starter-").takeIf { it != "global" },
                "global"
            ).distinct()
        }

    internal fun fallbackDTagsForPublicRelays(fetchedTags: Set<String>): List<String> =
        if (Region.GLOBAL.dTag in fetchedTags) emptyList() else listOf(Region.GLOBAL.dTag)

    fun fallbackFor(region: Region): List<String> {
        val regional = FALLBACK_BY_REGION[region].orEmpty()
        return (FALLBACK_GLOBAL + regional)
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { HEX64.matches(it) }
            .distinct()
            .take(MAX_PACK_ACCOUNTS)
    }

    fun parseFollowPack(event: NostrEvent): ParsedPack? {
        if (event.kind != NostrKind.FOLLOW_PACK) return null
        val dTag = event.tags
            .firstOrNull { it.size >= 2 && it[0] == "d" && it[1].isNotBlank() }
            ?.get(1)
            ?.trim()
            ?: return null
        val pubkeys = event.tags
            .asSequence()
            .filter { it.size >= 2 && it[0] == "p" }
            .map { it[1].trim().lowercase(Locale.ROOT) }
            .filter { HEX64.matches(it) }
            .distinct()
            .take(MAX_PACK_ACCOUNTS)
            .toList()
        if (pubkeys.isEmpty()) return null
        return ParsedPack(
            dTag = dTag,
            pubkeys = pubkeys,
            createdAt = event.createdAt,
            eventId = event.id
        )
    }

    data class AutoSeedUpdate(val follows: List<String>, val autoSeeded: Set<String>)

    fun updateAutoSeeded(
        existingFollows: Collection<String>,
        autoSeeded: Collection<String>,
        touched: Collection<String>,
        pack: List<String>,
        ownPubkeyHex: String?
    ): AutoSeedUpdate? {
        val me = ownPubkeyHex?.let(::norm)
        val packList = pack.map(::norm).filter { HEX64.matches(it) && it != me }.distinct().take(MAX_PACK_ACCOUNTS)
        if (packList.isEmpty()) return null
        val existing = existingFollows.map(::norm).filter { HEX64.matches(it) }.distinct()
        val existingSet = existing.toSet()
        val touchedSet = touched.map(::norm).toSet()
        val packSet = packList.toSet()
        val oldAuto = autoSeeded.map(::norm).toSet()
        val auto = oldAuto.filter { it in existingSet && it !in touchedSet }.toSet()
        val kept = existing.filter { it !in auto || it in packSet }
        val keptSet = kept.toSet()
        val keptAuto = auto.count { it in packSet }
        val realCount = existing.count { it !in auto && it != me }
        val addCap = if (realCount >= CUSTOM_FOLLOW_THRESHOLD) maxOf(0, auto.size - keptAuto) else MAX_PACK_ACCOUNTS
        val added = packList.filter { it !in keptSet && it !in touchedSet }.take(addCap)
        val follows = kept + added
        val newAuto = auto.filter { it in packSet }.toSet() + added
        if (follows == existing && newAuto == oldAuto) return null
        return AutoSeedUpdate(follows, newAuto)
    }

    fun migrateAutoSeeded(
        existingFollows: Collection<String>,
        knownStarter: Collection<String>,
        ownPubkeyHex: String?
    ): Set<String> {
        val me = ownPubkeyHex?.let(::norm)
        val known = knownStarter.map(::norm).toSet()
        val existing = existingFollows.map(::norm).filter { HEX64.matches(it) && it != me }.distinct()
        if (existing.count { it !in known } >= CUSTOM_FOLLOW_THRESHOLD) return emptySet()
        return existing.filter { it in known }.toSet()
    }

    fun seedForConfirmedEmpty(
        localFollows: Collection<String>,
        fetchedPack: List<String>?,
        fallback: List<String>,
        ownPubkeyHex: String?
    ): List<String>? {
        if (localFollows.isNotEmpty()) return null
        val me = ownPubkeyHex?.let(::norm)
        val source = fetchedPack?.takeIf { it.isNotEmpty() } ?: fallback
        return source.map(::norm)
            .filter { HEX64.matches(it) && it != me }
            .distinct()
            .take(MAX_PACK_ACCOUNTS)
            .ifEmpty { null }
    }

    fun mergePackLists(dTags: List<String>, packs: Map<String, List<String>>): List<String> {
        fun validKeys(tag: String): List<String> =
            packs[tag].orEmpty().map(::norm).filter { HEX64.matches(it) }.distinct()

        val globalKeys = validKeys(Region.GLOBAL.dTag)
        val firstLocalTag = dTags.firstOrNull { tag ->
            tag != Region.GLOBAL.dTag && validKeys(tag).isNotEmpty()
        }
        val localKeys = firstLocalTag?.let(::validKeys).orEmpty()

        val merged = LinkedHashSet<String>()
        globalKeys.firstOrNull()?.let { merged.add(it) }
        for (pk in localKeys) {
            if (merged.size >= MAX_PACK_ACCOUNTS) break
            merged.add(pk)
        }
        for (pk in globalKeys.drop(1)) {
            if (merged.size >= MAX_PACK_ACCOUNTS) break
            merged.add(pk)
        }
        return merged.toList()
    }

    fun packRelayOrder(relays: Collection<String>): List<String> {
        val rest = relays.map { it.trim() }
            .filter { it.isNotEmpty() && it.trimEnd('/') != PACK_RELAY }
        return (listOf(PACK_RELAY) + rest).distinctBy { it.trimEnd('/') }
    }

    fun isCacheStale(cachedRegionTag: String?, cachedAtMs: Long, regionTag: String, nowMs: Long): Boolean =
        cachedRegionTag != regionTag || cachedAtMs <= 0L || nowMs < cachedAtMs || nowMs - cachedAtMs >= CACHE_TTL_MS

    private fun isTorModeActive(context: Context?): Boolean =
        RouteController.modeFlow.value == RouteMode.TOR ||
            RouteController.statusFlow.value.mode == RouteMode.TOR ||
            (context != null && RouteController.getMode(context.applicationContext) == RouteMode.TOR)

    fun isCacheStale(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean = try {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val includeCountry = !isTorModeActive(context)
        isCacheStale(
            prefs.getString(KEY_CACHED_REGION, null),
            prefs.getLong(KEY_CACHED_AT_MS, 0L),
            resolveDeviceLocation().cacheKey(includeCountry),
            nowMs
        )
    } catch (_: Exception) {
        true
    }

    fun knownStarterAccounts(context: Context?): Set<String> {
        val out = LinkedHashSet<String>()
        (FALLBACK_GLOBAL + FALLBACK_BY_REGION.values.flatten()).forEach { out.add(norm(it)) }
        if (context != null) {
            try {
                val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                prefs.getString(KEY_CACHED_PUBKEYS, null).orEmpty().split(',').forEach { out.add(norm(it)) }
            } catch (_: Exception) {
            }
        }
        return out.filter { HEX64.matches(it) }.toSet()
    }

    private fun norm(key: String): String = key.trim().lowercase(Locale.ROOT)

    fun currentStarterFollows(context: Context? = null): List<String> {
        val location = resolveDeviceLocation()
        if (context != null) {
            val cached = loadCached(context, location, includeCountry = !isTorModeActive(context))
            if (cached.isNotEmpty()) return cached
        }
        return fallbackFor(location.macroRegion)
    }

    private fun loadCached(context: Context, location: ResolvedLocation, includeCountry: Boolean = true): List<String> {
        return try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.getString(KEY_CACHED_REGION, null) != location.cacheKey(includeCountry)) return emptyList()
            val raw = prefs.getString(KEY_CACHED_PUBKEYS, null).orEmpty()
            if (raw.isBlank()) return emptyList()
            raw.split(',')
                .map { it.trim().lowercase(Locale.ROOT) }
                .filter { HEX64.matches(it) }
                .distinct()
                .take(MAX_PACK_ACCOUNTS)
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun clearCache(context: Context): Boolean = try {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    } catch (_: Exception) {
        false
    }

    private fun saveCached(context: Context, location: ResolvedLocation, pubkeys: List<String>, includeCountry: Boolean = true) {
        try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putString(KEY_CACHED_REGION, location.cacheKey(includeCountry))
                .putString(KEY_CACHED_PUBKEYS, pubkeys.joinToString(","))
                .putLong(KEY_CACHED_AT_MS, System.currentTimeMillis())
                .apply()
        } catch (_: Exception) {
        }
    }

    suspend fun fetchFromRelays(
        context: Context,
        relays: List<String>,
        timeoutMs: Long = FETCH_TIMEOUT_MS
    ): List<String>? {
        val curators = CURATOR_PUBKEYS
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { HEX64.matches(it) }
            .distinct()
        if (curators.isEmpty()) return null
        val ordered = packRelayOrder(relays)

        val app = context.applicationContext
        val location = resolveDeviceLocation()
        val includeCountry = !isTorModeActive(app)
        val dTags = dTagsFor(location, includeCountry = includeCountry)
        val curatorSet = curators.toSet()

        fun buildFilter(tags: List<String>): NostrFilter =
            NostrFilter.Builder()
                .authors(*curators.toTypedArray())
                .kinds(NostrKind.FOLLOW_PACK)
                .tag("d", *tags.toTypedArray())
                .limit(10)
                .build()

        val bestByTag = ConcurrentHashMap<String, ParsedPack>()
        val relayManager = RelayPool.getInstance(app)
        val startedAt = System.currentTimeMillis()

        suspend fun ask(targets: List<String>, queryTags: List<String>, waitMs: Long, giveUpWhenDisconnected: Boolean) {
            if (targets.isEmpty() || queryTags.isEmpty() || waitMs <= 0L) return
            val filter = buildFilter(queryTags)
            val eoseRelays = ConcurrentHashMap.newKeySet<String>()
            val subId = relayManager.subscribe(
                filter = filter,
                handler = { ev ->
                    val author = ev.pubkey.lowercase(Locale.ROOT)
                    val sig = ev.sig
                    if (author in curatorSet &&
                        HEX64.matches(author) &&
                        sig != null &&
                        HEX128.matches(sig) &&
                        ev.isValidSignature()
                    ) {
                        val parsed = parseFollowPack(ev) ?: return@subscribe
                        if (parsed.dTag in queryTags) {
                            bestByTag.compute(parsed.dTag) { _, cur ->
                                if (cur == null ||
                                    parsed.createdAt > cur.createdAt ||
                                    (parsed.createdAt == cur.createdAt && parsed.eventId < cur.eventId)
                                ) parsed else cur
                            }
                        }
                    }
                },
                targetRelayUrls = targets,
                owner = FeedNetwork.OWNER,
                observeOnly = true,
                onEose = { r -> eoseRelays.add(r) }
            )
            try {
                var waited = 0L
                while (waited < waitMs) {
                    delay(150)
                    waited += 150
                    if (queryTags.all { bestByTag.containsKey(it) } && eoseRelays.isNotEmpty()) break
                    if (eoseRelays.isNotEmpty() && giveUpWhenDisconnected) break
                    if (giveUpWhenDisconnected && waited >= 600 &&
                        relayManager.relays.value.none { it.url.trimEnd('/') in targets.map { t -> t.trimEnd('/') } && it.isConnected }
                    ) break
                }
            } finally {
                try { relayManager.unsubscribe(subId) } catch (_: Exception) { }
            }
        }

        ask(ordered.take(1), dTags, minOf(PACK_RELAY_FIRST_MS, timeoutMs), giveUpWhenDisconnected = true)
        val fallbackTags = fallbackDTagsForPublicRelays(bestByTag.keys.toSet())
        if (fallbackTags.isNotEmpty()) {
            val left = timeoutMs - (System.currentTimeMillis() - startedAt)
            ask(ordered.drop(1), fallbackTags, left, giveUpWhenDisconnected = false)
        }

        if (bestByTag.isEmpty()) return null
        val result = mergePackLists(dTags, bestByTag.mapValues { it.value.pubkeys })
        if (result.isNotEmpty()) {
            saveCached(app, location, result, includeCountry = includeCountry)
        }
        return result.ifEmpty { null }
    }
}
