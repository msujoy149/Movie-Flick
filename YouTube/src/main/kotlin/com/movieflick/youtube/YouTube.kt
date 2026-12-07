package com.movieflick.youtube

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.nicehttp.RequestBodyTypes
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.kiosk.KioskExtractor
import org.schabi.newpipe.extractor.playlist.PlaylistInfoItem
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.net.URLDecoder
import java.net.URLEncoder
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode

class YouTube : MainAPI() {

    override var mainUrl = "https://www.youtube.com"
    override var name = "YouTube"
    override var lang = "hi"

    override val hasMainPage = true
    override val hasQuickSearch = true

    override val supportedTypes = setOf(
        TvType.Others,
        TvType.Live,
        TvType.TvSeries
    )

    private val service = ServiceList.YouTube

    /*
     * --------------------------------------------------
     * HOME
     * --------------------------------------------------
     */

    override val mainPage = mainPageOf(
        "music_india" to "Trending Music Videos",
        "movies" to "Movies",
        "hindi_movies" to "Hindi Movies",
        "anime" to "Anime",
        "live" to "Live",
        "religion" to "Religion"
    )

    /*
     * --------------------------------------------------
     * LIVE CHANNELS
     * --------------------------------------------------
     */

    private val allowedLiveChannels = listOf(

        // Indian Bengali News
        "Republic Bangla",
        "ABP Ananda",
        "News18 Bangla",
        "TV9 Bangla",
        "Kolkata TV",
        "Calcutta News",
        "R Plus News",
        "News Time Bangla",
        "Zee 24 Ghanta",
        "Ei Samay",

        // Bangladeshi Bengali News
        "Jamuna TV",
        "Somoy TV",
        "Ekattor TV",
        "ATN News",
        "Channel 24",
        "DBC News",
        "Independent Television",
        "News24",
        "RTV",
        "NTV",
        "Desh TV",
        "BanglaVision",
        "Nagorik TV",
        "Maasranga TV",

        // Indian Hindi News
        "Aaj Tak",
        "Republic Bharat",
        "ABP News",
        "News18 India",
        "Zee News",
        "TV9 Bharatvarsh",
        "India TV",
        "Times Now Navbharat",
        "NDTV India",
        "DD News",
        "News24",
        "News Nation",
        "India News",
        "Good News Today",

        // Indian English News
        "NDTV 24x7",
        "Times Now",
        "CNN-News18",
        "India Today",
        "WION"
    )

    /*
     * --------------------------------------------------
     * INDIAN MUSIC
     * --------------------------------------------------
     */

    private val indianMusicQueries = listOf(
        // First-pass queries are deliberately restricted to major official labels.
        "T-Series latest Hindi official music video 2026",
        "Zee Music Company latest Hindi official music video 2026",

        // Background queries add variety after the first paint.
        "Sony Music India latest Hindi official music video 2026",
        "Tips Official latest Hindi official music video 2026",
        "Saregama Music latest Hindi official music video 2026",
        "Times Music latest Hindi official music video 2026",
        "Universal Music India latest Hindi official music video 2026",
        "Panorama Music latest Hindi official music video 2026",
        "9XM latest Hindi official music video 2026",
        "Mastiii latest Hindi official music video 2026",
        "latest Bollywood movie song official video 2026",
        "latest Indian Bengali official music video 2026",
        "Bengali bhakti official music video 2026"
    )

    private val preferredMusicChannels = listOf(
        "T-Series",
        "Zee Music Company",
        "Sony Music India",
        "Sony Music South",
        "Tips Official",
        "Tips Music",
        "Saregama Music",
        "Times Music",
        "Universal Music India",
        "Panorama Music",
        "Ishtar Music",
        "Desi Music Factory",
        "Play DM Official",
        "9XM",
        "9XM Music",
        "Mastiii",
        "B4U Music",
        "Venus Music"
    )

    private val musicNonVideoKeywords = listOf(
        "audio",
        "official audio",
        "lyrical",
        "lyric video",
        "jukebox",
        "mix",
        "mashup",
        "medley",
        "nonstop",
        "full album",
        "album songs",
        "all songs",
        "collection",
        "playlist",
        "radio",
        "24/7",
        "lofi",
        "slowed",
        "reverb",
        "8d",
        "karaoke",
        "instrumental",
        "cover",
        "remix",
        "dj mix",
        "bass boosted",
        "only audio",
        "audio song"
    )

    private val musicVideoKeywords = listOf(
        "official video",
        "official music video",
        "video song",
        "music video",
        "full video",
        "official mv",
        "song video"
    )

    private fun isPreferredMusicChannel(name: String): Boolean {
        if (name.isBlank()) return false

        return preferredMusicChannels.any { preferred ->
            isSameChannel(name, preferred) ||
                name.contains(preferred, ignoreCase = true)
        }
    }

    private fun isMusicVideoCandidate(
        item: StreamInfoItem
    ): Boolean {
        if (item.streamType != StreamType.VIDEO_STREAM) return false
        if (item.isShortFormContent) return false

        val title = item.name
            ?.trim()
            .orEmpty()

        val uploader = item.uploaderName
            ?.trim()
            .orEmpty()

        if (title.isBlank()) return false

        if (containsAny(title, bangladeshKeywords)) return false
        if (containsAny(uploader, bangladeshKeywords)) return false
        if (containsAny(title, pakistanMusicKeywords)) return false
        if (containsAny(uploader, pakistanMusicKeywords)) return false
        if (containsAny(title, musicNonVideoKeywords)) return false

        // Avoid long compilations/mixes and tiny audio snippets.
        val duration = item.duration
        if (duration > 12 * 60L) return false
        if (duration in 1L..89L) return false

        val hasMusicVideoSignal =
            containsAny(title, musicVideoKeywords)

        val officialSignal =
            isPreferredMusicChannel(uploader)

        return hasMusicVideoSignal || officialSignal
    }

    private fun musicVideoScore(
        item: StreamInfoItem
    ): Int {
        val title = item.name
            ?.trim()
            .orEmpty()

        val uploader = item.uploaderName
            ?.trim()
            .orEmpty()

        val combined =
            "$title $uploader"

        var score = 0

        if (isPreferredMusicChannel(uploader)) score += 300
        if (containsAny(title, musicVideoKeywords)) score += 120

        if (combined.contains("2026", ignoreCase = true)) score += 60
        if (combined.contains("latest", ignoreCase = true)) score += 50
        if (combined.contains("new song", ignoreCase = true)) score += 40
        if (combined.contains("from the movie", ignoreCase = true)) score += 35
        if (combined.contains("full video", ignoreCase = true)) score += 25

        // Prefer normal music-video duration without touching DateWrapper.
        val duration = item.duration
        if (duration in 150L..480L) score += 20
        if (duration in 481L..720L) score += 5

        return score
    }

    /*
     * --------------------------------------------------
     * MOVIES
     * --------------------------------------------------
     */

    private val movieQueries = listOf(
        "Kolkata Bengali full movie",
        "Indian Bengali full movie",
        "Bengali dubbed full movie",
        "Bangla dubbed full movie",
        "Hindi full movie"
    )

    /*
     * --------------------------------------------------
     * HINDI MOVIES
     * --------------------------------------------------
     *
     * Priority:
     *
     * 1. South Indian Hindi Dubbed
     * 2. Popular / Blockbuster / Superhit
     * 3. Action
     * 4. Full Movie
     * 5. Latest / New Release
     * 6. General Hindi Movies
     */

    private val hindiMovieQueries = listOf(
        "South Indian Hindi dubbed full movie",
        "South Hindi dubbed blockbuster full movie",
        "South Indian new Hindi dubbed movie",
        "latest South Hindi dubbed full movie",
        "Hindi dubbed action movie full",
        "Goldmines Hindi dubbed full movie",
        "Goldmines new South Hindi dubbed movie",
        "latest Hindi full movie",
        "Hindi blockbuster full movie",
        "new Hindi dubbed movie 2026"
    )

    /*
     * --------------------------------------------------
     * ANIME / CARTOONS
     * --------------------------------------------------
     * Covers anime episodes, series playlists, animated films and cartoons.
     */
    private data class AnimeSearchQuery(
        val query: String,
        val languagePriority: Int,
        val movieQuery: Boolean
    )

    // Hindi dub first, English dub second, then other languages.
    // Movie/series searches are paired so the result row can alternate formats.
    private val animeSearchQueries = listOf(
        AnimeSearchQuery("Hindi dubbed anime movie full movie", 0, true),
        AnimeSearchQuery("Hindi dubbed anime full season episodes playlist", 0, false),
        AnimeSearchQuery("Hindi dubbed cartoon movie full movie", 0, true),
        AnimeSearchQuery("Hindi dubbed cartoon full episodes playlist", 0, false),
        AnimeSearchQuery("Hindi dubbed anime season full episodes official playlist", 0, false),
        AnimeSearchQuery("Hindi dubbed anime series complete season playlist", 0, false),
        AnimeSearchQuery("English dubbed anime movie full movie", 1, true),
        AnimeSearchQuery("English dubbed anime full season episodes playlist", 1, false),
        AnimeSearchQuery("English dubbed cartoon movie full movie", 1, true),
        AnimeSearchQuery("English dubbed cartoon full episodes playlist", 1, false),
        AnimeSearchQuery("English dubbed anime season full episodes official playlist", 1, false),
        AnimeSearchQuery("English dubbed anime series complete season playlist", 1, false),
        AnimeSearchQuery("Bangla dubbed anime movie full movie", 2, true),
        AnimeSearchQuery("Bangla dubbed anime full season episodes playlist", 2, false),
        AnimeSearchQuery("Bangla dubbed cartoon movie full movie", 2, true),
        AnimeSearchQuery("Bangla dubbed cartoon full episodes playlist", 2, false),
        AnimeSearchQuery("Bengali dubbed anime complete season playlist", 2, false),
        AnimeSearchQuery("anime movie full movie Japanese", 3, true),
        AnimeSearchQuery("anime full episodes playlist Japanese", 3, false),
        AnimeSearchQuery("animated cartoon movie full movie", 3, true),
        AnimeSearchQuery("cartoon full episodes playlist", 3, false)
    )

    private val animeExcludeKeywords = listOf(
        "amv", "edit", "fan edit", "reaction", "review", "explained",
        "recap", "trailer", "teaser", "shorts", "short video", "status",
        "gameplay", "walkthrough", "ost", "soundtrack", "opening song",
        "ending song", "compilation", "top 10", "tier list", "meme",
        "fight scene", "best moments", "power levels"
    )

    private val animeHindiLanguageKeywords = listOf(
        "hindi", "हिंदी", "हिन्दी", "hin dub", "hindi dubbed", "dubbed in hindi"
    )

    private val animeEnglishLanguageKeywords = listOf(
        "english", "eng dub", "english dubbed", "dubbed in english"
    )

    private val animeBanglaLanguageKeywords = listOf(
        "bangla", "bengali", "বাংলা", "bangla dub", "bengali dub",
        "bangla dubbed", "bengali dubbed", "বাংলা ডাব", "বাংলা ডাবিং"
    )

    private val animeOtherLanguageKeywords = listOf(
        "japanese", "subbed", "subtitles", "tamil", "telugu", "korean",
        "spanish", "french", "arabic", "portuguese"
    )

    private val bangladeshKeywords = listOf(
        "bangladesh",
        "bangladeshi",
        "dhallywood",
        "dhaka movie",
        "bd movie",
        "bangla natok"
    )

    private val pakistanMusicKeywords = listOf(
        "pakistan",
        "pakistani",
        "lollywood",
        "pakistani song",
        "pakistani music",
        "coke studio pakistan"
    )

    /*
     * --------------------------------------------------
     * BENGALI DUBBED RELIGIOUS SERIALS
     * --------------------------------------------------
     *
     * ONLY Hindi-origin religious/mythological shows
     * that have Bengali dubbed versions are targeted here.
     *
     * Direct Kolkata-original religious serials are NOT
     * the priority.
     *
     * Bengali candidates are always collected first.
     */

    private data class BengaliDubbedShow(
        val key: String,
        val bengaliNames: List<String>,
        val hindiNames: List<String>,
        val officialChannels: List<String>
    )

    private val bengaliDubbedShows = listOf(

        BengaliDubbedShow(
            key = "mahabharat",
            bengaliNames = listOf(
                "মহাভারত",
                "Mahabharat Bangla",
                "Mahabharat Bengali",
                "Mahabharat Bengali dubbed",
                "Mahabharat Bangla dubbed"
            ),
            hindiNames = listOf(
                "Mahabharat 2013",
                "Mahabharat Star Plus"
            ),
            officialChannels = listOf(
                "Star Jalsha",
                "Star Plus",
                "Star Bharat"
            )
        ),

        BengaliDubbedShow(
            key = "siya_ke_ram",
            bengaliNames = listOf(
                "সীতা",
                "Sita Bangla",
                "Sita Bengali",
                "Siya Ke Ram Bengali",
                "Siya Ke Ram Bangla"
            ),
            hindiNames = listOf(
                "Siya Ke Ram",
                "Siya Ke Ram Star Plus"
            ),
            officialChannels = listOf(
                "Star Jalsha",
                "Star Plus"
            )
        ),

        BengaliDubbedShow(
            key = "jai_shri_krishna",
            bengaliNames = listOf(
                "জয় শ্রী কৃষ্ণ",
                "জয় শ্রী কৃষ্ণ",
                "Jai Shri Krishna Bengali",
                "Jai Shri Krishna Bangla"
            ),
            hindiNames = listOf(
                "Jai Shri Krishna",
                "Jai Shri Krishna Colors"
            ),
            officialChannels = listOf(
                "Colors Bangla",
                "Colors TV",
                "Sagar Pictures"
            )
        ),

        BengaliDubbedShow(
            key = "devadidev_mahadev",
            bengaliNames = listOf(
                "দেবাদিদেব মহাদেব",
                "দেবাদিদেব মহাদেব বাংলা",
                "Devadidev Mahadev Bangla",
                "Devon Ke Dev Mahadev Bengali",
                "Devon Ke Dev Mahadev Bangla"
            ),
            hindiNames = listOf(
                "Devon Ke Dev Mahadev",
                "Devon Ke Dev Mahadev Life OK"
            ),
            officialChannels = listOf(
                "Star Jalsha",
                "Life OK",
                "Star Bharat"
            )
        ),

        BengaliDubbedShow(
            key = "sankatmochan_hanuman",
            bengaliNames = listOf(
                "মহাবলী হনুমান",
                "মহাবলী হনুমান বাংলা",
                "Sankatmochan Mahabali Hanuman Bengali",
                "Sankatmochan Mahabali Hanuman Bangla"
            ),
            hindiNames = listOf(
                "Sankatmochan Mahabali Hanuman",
                "Mahabali Hanuman Sony"
            ),
            officialChannels = listOf(
                "Sony AATH",
                "Sony Entertainment Television"
            )
        ),

        BengaliDubbedShow(
            key = "radhakrishn",
            bengaliNames = listOf(
                "রাধা কৃষ্ণ",
                "রাধাকৃষ্ণ",
                "Radha Krishna Bengali",
                "RadhaKrishn Bangla",
                "RadhaKrishn Bengali"
            ),
            hindiNames = listOf(
                "RadhaKrishn",
                "Radha Krishn Star Bharat"
            ),
            officialChannels = listOf(
                "Star Jalsha",
                "Star Bharat"
            )
        ),

        BengaliDubbedShow(
            key = "karmaphal_shani",
            bengaliNames = listOf(
                "কর্মফল দাতা শনি",
                "কর্মফলদাতা শনি",
                "জয় জয় শনি দেব",
                "Karmaphal Daata Shani Bengali",
                "Karmaphal Daata Shani Bangla"
            ),
            hindiNames = listOf(
                "Karmaphal Daata Shani",
                "Shani Colors TV"
            ),
            officialChannels = listOf(
                "Colors Bangla",
                "Colors TV"
            )
        ),

        BengaliDubbedShow(
            key = "vighnaharta_ganesh",
            bengaliNames = listOf(
                "বিঘ্নহর্তা শ্রী গণেশ",
                "বিঘ্নহর্তা গণেশ",
                "Vighnaharta Ganesh Bengali",
                "Vighnaharta Ganesh Bangla"
            ),
            hindiNames = listOf(
                "Vighnaharta Ganesh",
                "Vighnaharta Shree Ganesh"
            ),
            officialChannels = listOf(
                "Sony AATH",
                "Sony Entertainment Television"
            )
        ),

        BengaliDubbedShow(
            key = "shrimad_ramayan",
            bengaliNames = listOf(
                "শ্রীমদ রামায়ণ",
                "শ্রীমদ রামায়ণ",
                "Shrimad Ramayan Bangla",
                "Shrimad Ramayan Bengali"
            ),
            hindiNames = listOf(
                "Shrimad Ramayan",
                "Shrimad Ramayan Sony"
            ),
            officialChannels = listOf(
                "Sony AATH",
                "Sony Entertainment Television",
                "Sony LIV"
            )
        ),

        BengaliDubbedShow(
            key = "legend_of_hanuman",
            bengaliNames = listOf(
                "The Legend of Hanuman Bengali",
                "The Legend of Hanuman Bangla",
                "Legend of Hanuman Bangla"
            ),
            hindiNames = listOf(
                "The Legend of Hanuman",
                "Legend of Hanuman Hindi"
            ),
            officialChannels = listOf(
                "Disney",
                "DisneyPlusHotstar",
                "Hotstar"
            )
        ),

        BengaliDubbedShow(
            key = "suryaputra_karn",
            bengaliNames = listOf(
                "সূর্যপুত্র কর্ণ",
                "Suryaputra Karn Bengali",
                "Suryaputra Karn Bangla"
            ),
            hindiNames = listOf(
                "Suryaputra Karn"
            ),
            officialChannels = listOf(
                "Sony AATH",
                "Sony Entertainment Television",
                "Sony Pal"
            )
        ),

        BengaliDubbedShow(
            key = "dwarkadheesh",
            bengaliNames = listOf(
                "দ্বারকাধীশ",
                "দ্বারকাধীশ ভগবান শ্রী কৃষ্ণ",
                "Dwarkadheesh Bengali",
                "Dwarkadheesh Bangla"
            ),
            hindiNames = listOf(
                "Dwarkadheesh Bhagwaan Shree Krishna",
                "Dwarkadheesh"
            ),
            officialChannels = listOf(
                "Life OK",
                "Star Bharat"
            )
        ),

        BengaliDubbedShow(
            key = "mahakali",
            bengaliNames = listOf(
                "মহাকালী",
                "মহাকালী অন্ত হি আরম্ভ হ্যায়",
                "Mahakali Bengali",
                "Mahakali Bangla"
            ),
            hindiNames = listOf(
                "Mahakali Anth Hi Aarambh Hai",
                "Mahakali Colors"
            ),
            officialChannels = listOf(
                "Colors Bangla",
                "Colors TV"
            )
        ),

        BengaliDubbedShow(
            key = "jai_hanuman",
            bengaliNames = listOf(
                "জয় হনুমান",
                "জয় হনুমান",
                "Jai Hanuman Bengali",
                "Jai Hanuman Bangla"
            ),
            hindiNames = listOf(
                "Jai Hanuman"
            ),
            officialChannels = listOf(
                "Sony AATH",
                "Sony Entertainment Television"
            )
        ),

        BengaliDubbedShow(
            key = "mahima_shani",
            bengaliNames = listOf(
                "জয় জয় শনি দেব",
                "মহিমা শনি দেব কি বাংলা",
                "Mahima Shani Dev Ki Bengali",
                "Mahima Shani Dev Ki Bangla"
            ),
            hindiNames = listOf(
                "Mahima Shani Dev Ki"
            ),
            officialChannels = listOf(
                "Colors Bangla",
                "Colors TV"
            )
        ),

        BengaliDubbedShow(
            key = "bal_krishna",
            bengaliNames = listOf(
                "বাল কৃষ্ণ",
                "Bal Krishna Bengali",
                "Bal Krishna Bangla"
            ),
            hindiNames = listOf(
                "Bal Krishna",
                "Bal Krishna Hindi serial"
            ),
            officialChannels = listOf(
                "Colors Bangla",
                "Colors TV"
            )
        ),

        BengaliDubbedShow(
            key = "yashomati_nandlala",
            bengaliNames = listOf(
                "যশোমতী মাইয়া কে নন্দলালা",
                "Yashomati Maiyaa Ke Nandlala Bengali",
                "Yashomati Maiyaa Ke Nandlala Bangla"
            ),
            hindiNames = listOf(
                "Yashomati Maiyaa Ke Nandlala"
            ),
            officialChannels = listOf(
                "Colors Bangla",
                "Colors TV"
            )
        )
    )

    /*
     * --------------------------------------------------
     * ADDITIONAL HINDI RELIGIOUS SERIALS
     * --------------------------------------------------
     */

    private val additionalHindiReligionShows = listOf(
        "Ramayan Ramanand Sagar",
        "Shri Krishna Ramanand Sagar",
        "Mahabharat 1988",
        "Om Namah Shivay",
        "Vishnu Puran",
        "Jai Shri Krishna",
        "Devon Ke Dev Mahadev",
        "Vighnaharta Ganesh",
        "Jai Hanuman",
        "RadhaKrishn",
        "Siya Ke Ram",
        "Suryaputra Karn",
        "Karmaphal Daata Shani",
        "Mahakali Anth Hi Aarambh Hai",
        "Sankatmochan Mahabali Hanuman",
        "Dwarkadheesh Bhagwaan Shree Krishna",
        "Shani Dev",
        "Karamphal Data Shani",
        "Ganesh Leela",
        "Ram Siya Ke Luv Kush",
        "Jag Janani Maa Durga",
        "Jai Jag Janani Maa Durga",
        "Santoshi Maa",
        "Sita",
        "Sita Ram",
        "Luv Kush",
        "Radha Krishna",
        "Krishna Arjun",
        "Kahat Hanuman Jai Shri Ram",
        "Sharabha",
        "Paramavatar Shri Krishna",
        "RadhaKrishn full episodes",
        "Mahabharat full episodes Hindi",
        "Ramayan full episodes Hindi"
    )

    /*
     * --------------------------------------------------
     * RELIGION EXCLUDE
     * --------------------------------------------------
     */

    private val religionExcludeKeywords = listOf(
        "bhajan",
        "bhajans",
        "aarti",
        "aartis",
        "mantra",
        "mantras",
        "song",
        "songs",
        "music",
        "devotional songs",
        "playlist songs",
        "status",
        "shorts",
        "remix",
        "dj",
        "edit",
        "fan edit",
        "fan made",
        "fanmade",
        "reaction",
        "review",
        "explained",
        "story explained",
        "recap"
    )

    /*
     * --------------------------------------------------
     * BANGLADESH EXCLUDE
     * --------------------------------------------------
     */

    private val religionBangladeshKeywords = listOf(
        "bangladesh",
        "bangladeshi",
        "dhallywood",
        "dhaka",
        "bd",
        "bangla natok"
    )

    /*
     * --------------------------------------------------
     * RELIGION SERIES ALIASES
     * --------------------------------------------------
     */

    private val religionSeriesAliases = mapOf(

        "mahabharat" to listOf(
            "mahabharat",
            "mahabharata",
            "মহাভারত"
        ),

        "ramayan" to listOf(
            "ramayan",
            "ramayana",
            "রামায়ণ",
            "রামায়ণ"
        ),

        "siya_ke_ram" to listOf(
            "siya ke ram",
            "sita",
            "সীতা"
        ),

        "jai_shri_krishna" to listOf(
            "jai shri krishna",
            "shree krishna",
            "shri krishna",
            "জয় শ্রী কৃষ্ণ",
            "জয় শ্রী কৃষ্ণ"
        ),

        "devadidev_mahadev" to listOf(
            "devon ke dev mahadev",
            "devadidev mahadev",
            "devadidev",
            "mahadev",
            "দেবাদিদেব মহাদেব",
            "মহাদেব"
        ),

        "sankatmochan_hanuman" to listOf(
            "sankatmochan mahabali hanuman",
            "mahabali hanuman",
            "মহাবলী হনুমান"
        ),

        "radhakrishn" to listOf(
            "radhakrishn",
            "radha krishna",
            "radha krishn",
            "রাধাকৃষ্ণ",
            "রাধা কৃষ্ণ"
        ),

        "karmaphal_shani" to listOf(
            "karmaphal daata shani",
            "karmphal data shani",
            "karmaphal shani",
            "কর্মফল দাতা শনি"
        ),

        "vighnaharta_ganesh" to listOf(
            "vighnaharta ganesh",
            "shree ganesh",
            "shri ganesh",
            "বিঘ্নহর্তা গণেশ",
            "গণেশ"
        ),

        "shrimad_ramayan" to listOf(
            "shrimad ramayan",
            "শ্রীমদ রামায়ণ",
            "শ্রীমদ রামায়ণ"
        ),

        "legend_of_hanuman" to listOf(
            "legend of hanuman"
        ),

        "suryaputra_karn" to listOf(
            "suryaputra karn",
            "suryaputra karna",
            "সূর্যপুত্র কর্ণ"
        ),

        "dwarkadheesh" to listOf(
            "dwarkadheesh",
            "dwarkadhish",
            "দ্বারকাধীশ"
        ),

        "mahakali" to listOf(
            "mahakali",
            "mahakali anth hi aarambh hai",
            "মহাকালী"
        ),

        "jai_hanuman" to listOf(
            "jai hanuman",
            "জয় হনুমান",
            "জয় হনুমান"
        ),

        "mahima_shani" to listOf(
            "mahima shani dev ki",
            "mahima shani",
            "জয় জয় শনি দেব"
        ),

        "bal_krishna" to listOf(
            "bal krishna",
            "বাল কৃষ্ণ"
        ),

        "yashomati_nandlala" to listOf(
            "yashomati maiyaa ke nandlala",
            "yashomati",
            "যশোমতী"
        ),

        "om_namah_shivay" to listOf(
            "om namah shivay",
            "om namah shivaya"
        ),

        "vishnu_puran" to listOf(
            "vishnu puran",
            "বিষ্ণু পুরাণ"
        ),

        "ram_siyaa_ke_luv_kush" to listOf(
            "ram siya ke luv kush",
            "ram siya ke luvkush"
        ),

        "jag_janani_durga" to listOf(
            "jag janani maa durga",
            "jag janani durga"
        ),

        "santoshi_maa" to listOf(
            "santoshi maa",
            "santoshi ma"
        ),

        "paramavatar_shri_krishna" to listOf(
            "paramavatar shri krishna",
            "paramavatar krishna"
        ),

        "kahat_hanuman" to listOf(
            "kahat hanuman jai shri ram"
        ),

        "shani_dev" to listOf(
            "shani dev",
            "shani"
        ),

        "krishna_arjun" to listOf(
            "krishna arjun"
        ),

        "ganesh_leela" to listOf(
            "ganesh leela"
        )
    )

    /*
     * --------------------------------------------------
     * CACHE
     * --------------------------------------------------
     */

    private val pageCache =
        mutableMapOf<String, org.schabi.newpipe.extractor.Page?>()

    private val searchPageCache =
        mutableMapOf<String, org.schabi.newpipe.extractor.Page?>()

    private data class TimedHomeCache(
        val expiresAt: Long,
        val response: HomePageResponse
    )

    private val musicHomeCache =
        ConcurrentHashMap<String, TimedHomeCache>()

    private val movieHomeCache =
        ConcurrentHashMap<String, TimedHomeCache>()

    private val liveHomeCache =
        ConcurrentHashMap<String, TimedHomeCache>()

    private val religionHomeCache =
        ConcurrentHashMap<String, TimedHomeCache>()

    private val animeHomeCache =
        ConcurrentHashMap<String, TimedHomeCache>()

    private fun getCachedHomePage(
        cache: ConcurrentHashMap<String, TimedHomeCache>,
        key: String
    ): HomePageResponse? {

        val cached =
            cache[key]
                ?: return null

        return if (
            cached.expiresAt >
            System.currentTimeMillis()
        ) {
            cached.response
        } else {
            cache.remove(
                key,
                cached
            )
            null
        }
    }

    private fun putCachedHomePage(
        cache: ConcurrentHashMap<String, TimedHomeCache>,
        key: String,
        response: HomePageResponse,
        ttlMs: Long
    ) {

        cache[key] =
            TimedHomeCache(
                System.currentTimeMillis() +
                    ttlMs,
                response
            )
    }

    /*
     * --------------------------------------------------
     * FAST SEARCH
     * --------------------------------------------------
     *
     * Maximum 6 simultaneous searches.
     * Individual search timeout = 8 seconds.
     */

    private suspend fun fetchSearchItemsInBatches(
        queries: List<String>,
        batchSize: Int = 6,
        fastMode: Boolean = false,
        continuationSection: String? = null
    ): List<List<InfoItem>> {

        val cleanQueries =
            queries
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()

        if (cleanQueries.isEmpty()) {
            return emptyList()
        }

        /*
         * Fast path:
         * - only the first two high-value queries
         * - both in parallel
         * - tight total timeout
         *
         * This is the important latency guard for first paint.
         */
        if (fastMode) {
            val fastQueries =
                cleanQueries.take(2)

            return withTimeoutOrNull(
                1_650L
            ) {
                coroutineScope {
                    fastQueries.map { query ->
                        async(
                            Dispatchers.IO
                        ) {
                            withTimeoutOrNull(
                                1_350L
                            ) {
                                runCatching {
                                    val extractor =
                                        service.getSearchExtractor(
                                            query
                                        )

                                    extractor.fetchPage()

                                    val initialPage =
                                        extractor.initialPage

                                    if (continuationSection != null) {
                                        updateSearchContinuation(
                                            continuationSection,
                                            query,
                                            initialPage.nextPage
                                        )
                                    }

                                    initialPage
                                        .items
                                        .toList()
                                }.getOrElse {
                                    emptyList()
                                }
                            } ?: emptyList()
                        }
                    }.awaitAll()
                }
            } ?: emptyList()
        }

        val results =
            mutableListOf<List<InfoItem>>()

        for (
            batch in cleanQueries.chunked(
                batchSize
            )
        ) {
            val batchResults =
                coroutineScope {
                    batch.map { query ->
                        async(
                            Dispatchers.IO
                        ) {
                            withTimeoutOrNull(
                                8_000L
                            ) {
                                try {
                                    val extractor =
                                        service.getSearchExtractor(
                                            query
                                        )

                                    extractor.fetchPage()

                                    val initialPage =
                                        extractor.initialPage

                                    if (continuationSection != null) {
                                        updateSearchContinuation(
                                            continuationSection,
                                            query,
                                            initialPage.nextPage
                                        )
                                    }

                                    initialPage
                                        .items
                                        .toList()
                                } catch (
                                    _: Exception
                                ) {
                                    emptyList()
                                }
                            } ?: emptyList()
                        }
                    }.awaitAll()
                }

            results.addAll(
                batchResults
            )
        }

        return results
    }

    /*
     * --------------------------------------------------
     * ANIME HOME SECTION
     * --------------------------------------------------
     */

    private data class AnimeMovieCandidate(
        val title: String,
        val url: String,
        val poster: String?,
        val languagePriority: Int
    )

    private data class AnimeRelatedMedia(
        val mediaId: Int,
        val sourceMediaId: Int,
        val titles: List<String>,
        val relationType: String,
        val format: String?,
        val seasonYear: Int?,
        val startYear: Int?,
        val startMonth: Int?,
        val startDay: Int?
    )

    private data class AnimePlaylistCandidate(
        val title: String,
        val url: String,
        val poster: String?,
        val uploader: String,
        val languagePriority: Int,
        val seasonNumber: Int?,
        val seriesTitle: String,
        val seriesKey: String,
        val uploaderUrl: String? = null,
        val uploaderVerified: Boolean = false,
        val streamCount: Long = 0L,
        val mediaId: Int? = null,
        val prequelIds: Set<Int> = emptySet(),
        val sequelIds: Set<Int> = emptySet(),
        val relatedMedia: List<AnimeRelatedMedia> = emptyList(),
        val mediaFormat: String? = null,
        val seasonYear: Int? = null,
        val startYear: Int? = null,
        val startMonth: Int? = null,
        val startDay: Int? = null,
        val canonicalTitle: String? = null
    )

    private data class AnimeSeasonSource(
        val season: Int,
        val title: String,
        val url: String,
        val poster: String?,
        val languagePriority: Int
    )

    private data class AniListAnimeMetadata(
        val mediaId: Int,
        val titles: List<String>,
        val format: String?,
        val seasonYear: Int?,
        val startYear: Int?,
        val startMonth: Int?,
        val startDay: Int?,
        val prequelIds: Set<Int>,
        val sequelIds: Set<Int>,
        val relatedMedia: List<AnimeRelatedMedia>
    )

    private data class AnimeSeriesPayload(
        val title: String,
        val seasons: List<AnimeSeasonSource>
    )

    private data class AnimeSeriesCard(
        val response: SearchResponse,
        val languagePriority: Int,
        val latestSeason: Int,
        val identity: String
    )

    private val animeSourceMovies =
        ConcurrentHashMap<String, AnimeMovieCandidate>()

    private val animeSourcePlaylists =
        ConcurrentHashMap<String, AnimePlaylistCandidate>()

    private val animeMetadataCache =
        ConcurrentHashMap<String, AniListAnimeMetadata>()

    private val aniListObjectMapper = ObjectMapper()

    private val aniListRequestMutex = Mutex()
    @Volatile
    private var lastAniListRequestAt = 0L

    private fun animeLanguagePriority(
        title: String,
        uploader: String,
        fallback: Int
    ): Int {
        val combined = "$title $uploader"

        return when {
            containsAny(combined, animeHindiLanguageKeywords) -> 0
            containsAny(combined, animeEnglishLanguageKeywords) -> 1
            containsAny(combined, animeBanglaLanguageKeywords) -> 2
            containsAny(combined, animeOtherLanguageKeywords) -> 3
            else -> fallback.coerceIn(0, 3)
        }
    }

    private fun isAnimeCandidate(
        title: String,
        uploader: String
    ): Boolean {
        val combined = "$title $uploader"

        if (title.isBlank()) return false
        if (containsAny(combined, animeExcludeKeywords)) return false
        if (containsAny(combined, bangladeshKeywords)) return false

        // Results come from Anime/Cartoon-specific search queries. Do not require
        // a franchise name whitelist: official uploads often use arc-specific titles.
        return true
    }

    private fun extractAnimeSeasonNumber(value: String): Int? {
        val ordinalMatch = Regex(
            """(?i)\b(1st|first|2nd|second|3rd|third|4th|fourth|5th|fifth|6th|sixth|7th|seventh|8th|eighth|9th|ninth|10th|tenth)\s+season\b"""
        ).find(value)

        val ordinalNumber = ordinalMatch?.groupValues?.getOrNull(1)?.lowercase()?.let {
            when (it) {
                "1st", "first" -> 1
                "2nd", "second" -> 2
                "3rd", "third" -> 3
                "4th", "fourth" -> 4
                "5th", "fifth" -> 5
                "6th", "sixth" -> 6
                "7th", "seventh" -> 7
                "8th", "eighth" -> 8
                "9th", "ninth" -> 9
                "10th", "tenth" -> 10
                else -> null
            }
        }
        if (ordinalNumber != null) return ordinalNumber

        val seasonMatch = Regex(
            """(?i)\b(?:season|series|s)\s*[-:#]?\s*(\d{1,2}|one|two|three|four|five|six|seven|eight|nine|ten)\b"""
        ).find(value)

        val partMatch = Regex(
            """(?i)\b(?:part|cour|volume|vol\.?)\s*[-:#]?\s*(\d{1,2}|one|two|three|four|five|six|seven|eight|nine|ten)\b"""
        ).find(value)

        val token = (seasonMatch ?: partMatch)
            ?.groupValues
            ?.getOrNull(1)
            ?.lowercase()
            ?: return null

        val wordNumbers = mapOf(
            "one" to 1, "two" to 2, "three" to 3, "four" to 4,
            "five" to 5, "six" to 6, "seven" to 7, "eight" to 8,
            "nine" to 9, "ten" to 10
        )

        return token.toIntOrNull()
            ?: wordNumbers[token]
    }

    private fun animeSeriesDisplayTitle(value: String): String {
        return value
            .replace(Regex("""(?i)\b(?:season|series|s)\s*[-:#]?\s*(?:\d{1,2}|one|two|three|four|five|six|seven|eight|nine|ten)\b"""), " ")
            .replace(Regex("""(?i)\b(?:part|cour|volume|vol\.?)\s*[-:#]?\s*(?:\d{1,2}|one|two|three|four|five|six|seven|eight|nine|ten)\b"""), " ")
            .replace(Regex("""(?i)\b(?:episode|episodes|ep)\s*\.?\s*\d+(?:\s*[-~–]\s*\d+)?\b"""), " ")
            .replace(Regex("""(?i)\b(?:full|complete|all)\s+(?:anime|episodes?|season|movie|film)\b"""), " ")
            .replace(Regex("""(?i)\b(?:hindi|english|japanese|tamil|telugu|korean|bengali|bangla|dubbed|dub|subbed|sub)\b"""), " ")
            .replace(Regex("""(?i)\b(?:official|playlist|full|series|anime|cartoon|episodes?|movie|film)\b"""), " ")
            .replace(Regex("""[|•:(){}]+"""), " ")
            .replace("[", " ")
            .replace("]", " ")
            .replace(Regex("""\s+the$""", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .ifBlank { value.trim() }
    }

    private fun normalizeAnimeSeriesKey(value: String): String {
        return animeSeriesDisplayTitle(value)
            .lowercase()
            .replace("é", "e")
            .replace("ó", "o")
            .replace(Regex("""[^\p{L}\p{N}]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun encodeAnimeSeriesUrl(
        payload: AnimeSeriesPayload
    ): String {
        val lines = mutableListOf(
            URLEncoder.encode(payload.title, "UTF-8")
        )

        payload.seasons.sortedBy { it.season }.forEach { season ->
            lines.add(
                listOf(
                    season.season.toString(),
                    URLEncoder.encode(season.title, "UTF-8"),
                    URLEncoder.encode(season.url, "UTF-8"),
                    URLEncoder.encode(season.poster.orEmpty(), "UTF-8"),
                    season.languagePriority.toString()
                ).joinToString("\t")
            )
        }

        return ANIME_SERIES_URL_PREFIX +
            URLEncoder.encode(lines.joinToString("\n"), "UTF-8")
    }

    private fun decodeAnimeSeriesUrl(
        url: String
    ): AnimeSeriesPayload? {
        return try {
            val rawUrl = url.trim()
            val internalUrlIndex = rawUrl.indexOf(ANIME_SERIES_URL_PREFIX)
            if (internalUrlIndex < 0) return null

            val encodedPayload = rawUrl.substring(
                internalUrlIndex + ANIME_SERIES_URL_PREFIX.length
            ).substringBefore("?").substringBefore("#")

            val raw = URLDecoder.decode(encodedPayload, "UTF-8")
            val lines = raw.split("\n")
            val title = URLDecoder.decode(
                lines.firstOrNull().orEmpty(),
                "UTF-8"
            ).trim()

            if (title.isBlank()) return null

            val seasons = lines.drop(1).mapNotNull { line ->
                val fields = line.split("\t")
                if (fields.size < 5) return@mapNotNull null

                val season = fields[0].toIntOrNull()
                    ?.takeIf { it in 1..99 }
                    ?: return@mapNotNull null

                val seasonTitle = URLDecoder.decode(fields[1], "UTF-8")
                val playlistUrl = URLDecoder.decode(fields[2], "UTF-8")
                val poster = URLDecoder.decode(fields[3], "UTF-8")
                    .takeIf { it.isNotBlank() }
                val language = (fields[4].toIntOrNull() ?: 3).coerceIn(0, 3)

                if (!playlistUrl.contains("playlist?list=", ignoreCase = true)) {
                    return@mapNotNull null
                }

                AnimeSeasonSource(
                    season = season,
                    title = seasonTitle,
                    url = playlistUrl,
                    poster = poster,
                    languagePriority = language
                )
            }.distinctBy { it.season }.sortedBy { it.season }

            if (seasons.size < 2) null else AnimeSeriesPayload(title, seasons)
        } catch (_: Exception) {
            null
        }
    }

    private fun isAnimeSeasonFormat(format: String?): Boolean {
        return format?.uppercase()?.let {
            it in setOf("TV", "TV_SHORT", "ONA", "OVA")
        } == true
    }

    private fun animeMetadataLookupTitle(value: String): String {
        return value
            .replace(
                Regex("""(?i)\b(1st|first|2nd|second|3rd|third|4th|fourth|5th|fifth|6th|sixth|7th|seventh|8th|eighth|9th|ninth|10th|tenth)\s+season\b""")
            ) { match ->
                val number = when (match.groupValues[1].lowercase()) {
                    "1st", "first" -> 1
                    "2nd", "second" -> 2
                    "3rd", "third" -> 3
                    "4th", "fourth" -> 4
                    "5th", "fifth" -> 5
                    "6th", "sixth" -> 6
                    "7th", "seventh" -> 7
                    "8th", "eighth" -> 8
                    "9th", "ninth" -> 9
                    "10th", "tenth" -> 10
                    else -> 0
                }
                " Season $number "
            }
            .replace(
                Regex("""(?i)\b(?:hindi|english|japanese|tamil|telugu|korean|bengali|bangla|dubbed|dub|subbed|sub)\b"""),
                " "
            )
            .replace(
                Regex("""(?i)\b(?:1st|first|2nd|second|3rd|third|4th|fourth|5th|fifth|6th|sixth|7th|seventh|8th|eighth|9th|ninth|10th|tenth)\s+season\b"""),
                " "
            )
            .replace(
                Regex("""(?i)\b(?:episode|episodes|ep)\s*\.?\s*\d+(?:\s*[-~–]\s*\d+)?\b"""),
                " "
            )
            .replace(
                Regex("""(?i)\b(?:full|complete|all)\s+(?:anime|episodes?|season|movie|film)\b"""),
                " "
            )
            .replace(
                Regex("""(?i)\b(?:official|playlist|full|anime|cartoon|episodes?|movie|film)\b"""),
                " "
            )
            .replace(Regex("""[|•:(){}\[\]]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun normalizeAnimeMetadataLookupKey(value: String): String {
        return animeMetadataLookupTitle(value)
            .lowercase()
            .replace("é", "e")
            .replace("ó", "o")
            .replace(Regex("""[^\p{L}\p{N}]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun metadataMatchScore(
        candidateTitle: String,
        metadataTitles: List<String>
    ): Int {
        val candidate = normalizeAnimeMetadataLookupKey(candidateTitle)
        if (candidate.isBlank()) return 0

        val candidateTokens = candidate.split(" ").filter { it.isNotBlank() }.toSet()
        var best = 0

        for (title in metadataTitles) {
            val normalized = normalizeAnimeMetadataLookupKey(title)
            if (normalized.isBlank()) continue

            val score = when {
                normalized == candidate -> 100
                normalized.contains(candidate) || candidate.contains(normalized) -> 88
                else -> {
                    val tokens = normalized.split(" ").filter { it.isNotBlank() }.toSet()
                    val overlap = candidateTokens.intersect(tokens).size
                    if (candidateTokens.isEmpty() || tokens.isEmpty()) 0
                    else ((overlap.toDouble() / maxOf(candidateTokens.size, tokens.size)) * 100)
                        .toInt()
                }
            }

            best = maxOf(best, score)
        }

        return best
    }

    private suspend fun fetchAniListMetadataBatch(
        titles: List<String>
    ): Map<String, AniListAnimeMetadata> {
        if (titles.isEmpty()) return emptyMap()

        val variableNames = titles.indices.map { "search$it" }
        val variables = aniListObjectMapper.createObjectNode()
        titles.forEachIndexed { index, title ->
            variables.put(variableNames[index], title)
        }

        val query = buildString {
            append("query(")
            append(variableNames.joinToString(",") { "\$$it: String!" })
            append("){")
            titles.indices.forEach { index ->
                val variable = variableNames[index]
                append(
                    """
                    q$index: Page(page: 1, perPage: 10) {
                      media(search: ${'$'}$variable, type: ANIME, sort: SEARCH_MATCH) {
                        id
                        title { english romaji native }
                        synonyms
                        format
                        seasonYear
                        startDate { year month day }
                        relations {
                          edges {
                            relationType
                            node {
                              id
                              title { english romaji native }
                              synonyms
                              format
                              seasonYear
                              startDate { year month day }
                            }
                          }
                        }
                      }
                    }
                    """.trimIndent()
                )
            }
            append("}")
        }

        val requestPayload = aniListObjectMapper.createObjectNode()
            .put("query", query)
            .set<ObjectNode>("variables", variables)

        val requestBody = requestPayload.toString()
            .toRequestBody("application/json".toMediaTypeOrNull())

        val response = runCatching {
            aniListRequestMutex.withLock {
                val now = System.currentTimeMillis()
                val waitMs = (ANILIST_MIN_REQUEST_INTERVAL_MS -
                    (now - lastAniListRequestAt)).coerceAtLeast(0L)
                if (waitMs > 0L) delay(waitMs)
                lastAniListRequestAt = System.currentTimeMillis()

                withTimeoutOrNull(ANILIST_REQUEST_TIMEOUT_MS) {
                    app.post(
                        ANILIST_GRAPHQL_URL,
                        requestBody = requestBody,
                        headers = mapOf(
                            "Content-Type" to "application/json",
                            "Accept" to "application/json",
                            "User-Agent" to "Movie-Flick-YouTube/1.0"
                        )
                    )
                }
            }
        }.getOrNull() ?: return emptyMap()

        return runCatching {
            val root = aniListObjectMapper.readTree(response.text)
            val data = root.path("data")
            if (data.isMissingNode || data.isNull) return@runCatching emptyMap()

            val resolved = linkedMapOf<String, AniListAnimeMetadata>()

            titles.forEachIndexed { index, searchTitle ->
                val mediaItems = data.path("q$index").path("media")
                if (!mediaItems.isArray) return@forEachIndexed

                var bestMetadata: AniListAnimeMetadata? = null
                var bestScore = 0

                for (media in mediaItems) {
                    val id = media.path("id").asInt(0)
                    if (id <= 0) continue

                    val metadataTitles = readAniListTitles(
                        media.path("title"),
                        media.path("synonyms")
                    )

                    val score = metadataMatchScore(searchTitle, metadataTitles)
                    if (score <= bestScore || score < ANILIST_MIN_TITLE_MATCH_SCORE) continue

                    val startDate = media.path("startDate")
                    val prequelIds = linkedSetOf<Int>()
                    val sequelIds = linkedSetOf<Int>()
                    val relatedMedia = mutableListOf<AnimeRelatedMedia>()
                    val edges = media.path("relations").path("edges")

                    if (edges.isArray) {
                        for (edge in edges) {
                            val relationType = edge.path("relationType").asText("")
                            if (relationType !in setOf("PREQUEL", "SEQUEL")) continue

                            val node = edge.path("node")
                            val relatedId = node.path("id").asInt(0)
                            val relatedFormat = node.path("format")
                                .asText("")
                                .takeIf { it.isNotBlank() }
                            if (relatedId <= 0 || !isAnimeSeasonFormat(relatedFormat)) {
                                continue
                            }

                            when (relationType) {
                                "PREQUEL" -> prequelIds.add(relatedId)
                                "SEQUEL" -> sequelIds.add(relatedId)
                            }

                            val relatedStartDate = node.path("startDate")
                            relatedMedia.add(
                                AnimeRelatedMedia(
                                    mediaId = relatedId,
                                    sourceMediaId = id,
                                    titles = readAniListTitles(
                                        node.path("title"),
                                        node.path("synonyms")
                                    ).take(6),
                                    relationType = relationType,
                                    format = relatedFormat,
                                    seasonYear = node.path("seasonYear").asInt(0)
                                        .takeIf { it in 1900..2100 },
                                    startYear = relatedStartDate.path("year").asInt(0)
                                        .takeIf { it in 1900..2100 },
                                    startMonth = relatedStartDate.path("month").asInt(0)
                                        .takeIf { it in 1..12 },
                                    startDay = relatedStartDate.path("day").asInt(0)
                                        .takeIf { it in 1..31 }
                                )
                            )
                        }
                    }

                    bestMetadata = AniListAnimeMetadata(
                        mediaId = id,
                        titles = metadataTitles,
                        format = media.path("format").asText("")
                            .takeIf { it.isNotBlank() },
                        seasonYear = media.path("seasonYear").asInt(0)
                            .takeIf { it in 1900..2100 },
                        startYear = startDate.path("year").asInt(0)
                            .takeIf { it in 1900..2100 },
                        startMonth = startDate.path("month").asInt(0)
                            .takeIf { it in 1..12 },
                        startDay = startDate.path("day").asInt(0)
                            .takeIf { it in 1..31 },
                        prequelIds = prequelIds,
                        sequelIds = sequelIds,
                        relatedMedia = relatedMedia
                    )
                    bestScore = score
                }

                bestMetadata?.let { metadata ->
                    resolved[normalizeAnimeMetadataLookupKey(searchTitle)] = metadata
                }
            }

            resolved
        }.getOrElse { emptyMap() }
    }

    private fun readAniListTitles(
        titleObject: JsonNode,
        synonymsNode: JsonNode
    ): List<String> {
        val titles = mutableListOf<String>()

        listOf("english", "romaji", "native").forEach { field ->
            val value = titleObject.path(field)
                .takeIf { !it.isMissingNode && !it.isNull }
                ?.asText()
                ?.trim()
            if (!value.isNullOrBlank()) titles.add(value)
        }

        if (synonymsNode.isArray) {
            for (synonym in synonymsNode) {
                val value = synonym.asText("").trim()
                if (value.isNotBlank()) titles.add(value)
            }
        }

        return titles.distinct()
    }

    private suspend fun enrichAnimePlaylistMetadata(
        candidates: List<AnimePlaylistCandidate>
    ): List<AnimePlaylistCandidate> {
        val uniqueTitles = candidates
            .map { animeMetadataLookupTitle(it.title) }
            .filter { it.isNotBlank() }
            .distinctBy { normalizeAnimeMetadataLookupKey(it) }

        val missingTitles = uniqueTitles.filter {
            !animeMetadataCache.containsKey(normalizeAnimeMetadataLookupKey(it))
        }

        for (batch in missingTitles.chunked(ANILIST_QUERY_BATCH_SIZE)) {
            val fetched = fetchAniListMetadataBatch(batch)
            fetched.forEach { (key, value) ->
                animeMetadataCache[key] = value
            }
        }

        return candidates.map { candidate ->
            val metadata = animeMetadataCache[
                normalizeAnimeMetadataLookupKey(candidate.title)
            ] ?: return@map candidate

            // A related media ID obtained from an explicit AniList relation is
            // authoritative. Do not replace it with a weaker title-search match.
            if (candidate.mediaId != null && candidate.mediaId != metadata.mediaId) {
                return@map candidate
            }

            candidate.copy(
                mediaId = candidate.mediaId ?: metadata.mediaId,
                prequelIds = metadata.prequelIds + candidate.prequelIds,
                sequelIds = metadata.sequelIds + candidate.sequelIds,
                relatedMedia = (candidate.relatedMedia + metadata.relatedMedia)
                    .distinctBy { it.mediaId },
                mediaFormat = candidate.mediaFormat ?: metadata.format,
                seasonYear = candidate.seasonYear ?: metadata.seasonYear,
                startYear = candidate.startYear ?: metadata.startYear,
                startMonth = candidate.startMonth ?: metadata.startMonth,
                startDay = candidate.startDay ?: metadata.startDay,
                canonicalTitle = candidate.canonicalTitle
                    ?: metadata.titles.firstOrNull()
            )
        }
    }

    private suspend fun discoverRelatedAnimePlaylists(
        seedCandidates: List<AnimePlaylistCandidate>
    ): List<AnimePlaylistCandidate> {
        if (seedCandidates.isEmpty()) return emptyList()

        val discovered = linkedMapOf<String, AnimePlaylistCandidate>()
        val knownPlaylistUrls = seedCandidates.map { it.url }.toMutableSet()
        val knownMediaIds = seedCandidates.mapNotNull { it.mediaId }.toMutableSet()
        var frontier = seedCandidates
        var pendingTargets = emptyList<AnimeRelatedMedia>()

        repeat(ANILIST_MAX_SEASON_HOPS) {
            val newTargets = (pendingTargets + frontier.flatMap { it.relatedMedia })
                .filter { isAnimeSeasonFormat(it.format) }
                .filter { it.titles.any { title -> title.isNotBlank() } }
                .distinctBy { it.mediaId }
                .filter { it.mediaId !in knownMediaIds }

            val relatedTargets = newTargets.take(ANILIST_MAX_RELATED_MEDIA_PER_HOP)
            pendingTargets = newTargets.drop(ANILIST_MAX_RELATED_MEDIA_PER_HOP)
            relatedTargets.forEach { knownMediaIds.add(it.mediaId) }

            if (relatedTargets.isEmpty()) return discovered.values.toList()

            val queryJobs = mutableListOf<Pair<AnimeRelatedMedia, AnimeSearchQuery>>()

            for (target in relatedTargets) {
                val searchTitle = target.titles.firstOrNull { it.isNotBlank() } ?: continue

                queryJobs.add(
                    target to AnimeSearchQuery(
                        "Hindi dubbed \"$searchTitle\" full episodes playlist",
                        0,
                        false
                    )
                )
                queryJobs.add(
                    target to AnimeSearchQuery(
                        "English dubbed \"$searchTitle\" full episodes playlist",
                        1,
                        false
                    )
                )
                queryJobs.add(
                    target to AnimeSearchQuery(
                        "Bangla dubbed \"$searchTitle\" full episodes playlist",
                        2,
                        false
                    )
                )
                queryJobs.add(
                    target to AnimeSearchQuery(
                        "\"$searchTitle\" anime full episodes playlist",
                        3,
                        false
                    )
                )
            }

            val uniqueJobs = queryJobs.distinctBy {
                it.second.query.lowercase()
            }

            if (uniqueJobs.isEmpty()) return discovered.values.toList()

            val searchResults = fetchSearchItemsInBatches(
                uniqueJobs.map { it.second.query },
                batchSize = 5,
                fastMode = false,
                continuationSection = null
            )

            val newCandidates = mutableListOf<AnimePlaylistCandidate>()

            for (jobIndex in uniqueJobs.indices) {
                val target = uniqueJobs[jobIndex].first
                val query = uniqueJobs[jobIndex].second
                val items = searchResults.getOrNull(jobIndex).orEmpty()

                for (item in items) {
                    val playlist = item as? PlaylistInfoItem ?: continue
                    val title = playlist.name?.trim().orEmpty()
                    val url = playlist.url?.trim().orEmpty()
                    val uploader = playlist.uploaderName?.trim().orEmpty()

                    if (title.isBlank() || url.isBlank()) continue
                    if (url in knownPlaylistUrls) continue
                    if (!url.contains("playlist?list=", ignoreCase = true)) continue
                    if (!isAnimeCandidate(title, uploader)) continue

                    val normalizedResultTitle = animeSeriesDisplayTitle(title)
                    val matchScore = target.titles.maxOfOrNull { metadataTitle ->
                        metadataMatchScore(
                            normalizedResultTitle,
                            listOf(metadataTitle)
                        )
                    } ?: 0

                    if (matchScore < ANILIST_MIN_TITLE_MATCH_SCORE) continue

                    knownPlaylistUrls.add(url)
                    val canonicalTitle = target.titles.firstOrNull { it.isNotBlank() }
                        ?: normalizedResultTitle
                    val prequelIds = if (target.relationType == "SEQUEL") {
                        setOf(target.sourceMediaId)
                    } else {
                        emptySet()
                    }
                    val sequelIds = if (target.relationType == "PREQUEL") {
                        setOf(target.sourceMediaId)
                    } else {
                        emptySet()
                    }

                    newCandidates.add(
                        AnimePlaylistCandidate(
                            title = title,
                            url = url,
                            poster = playlist.thumbnails.lastOrNull()?.url,
                            uploader = uploader,
                            languagePriority = animeLanguagePriority(
                                title,
                                uploader,
                                query.languagePriority
                            ),
                            seasonNumber = extractAnimeSeasonNumber(title),
                            seriesTitle = canonicalTitle,
                            seriesKey = normalizeAnimeSeriesKey(canonicalTitle),
                            uploaderUrl = playlist.uploaderUrl,
                            uploaderVerified = playlist.isUploaderVerified,
                            streamCount = playlist.streamCount,
                            mediaId = target.mediaId,
                            prequelIds = prequelIds,
                            sequelIds = sequelIds,
                            mediaFormat = target.format,
                            seasonYear = target.seasonYear,
                            startYear = target.startYear,
                            startMonth = target.startMonth,
                            startDay = target.startDay,
                            canonicalTitle = canonicalTitle
                        )
                    )
                }
            }

            if (newCandidates.isEmpty()) {
                frontier = emptyList()
                if (pendingTargets.isEmpty()) return discovered.values.toList()
                return@repeat
            }

            val enrichedNext = enrichAnimePlaylistMetadata(
                newCandidates.distinctBy { it.url }
            )

            enrichedNext.forEach { candidate ->
                discovered[candidate.url] = candidate
            }
            frontier = enrichedNext
        }

        return discovered.values.toList()
    }

    private suspend fun getAnimePage(
        page: Int
    ): HomePageResponse {
        if (page > 1) {
            return getCachedHomePageChunk("anime", "Anime", page)
        }

        val cached = cachedResponses("anime", "anime")
        if (cached.isNotEmpty()) {
            startCoreBackgroundWarmup()
            return newHomePageResponse(
                listOf(
                    HomePageList("Anime", cached.take(FAST_VISIBLE_COUNT), true)
                ),
                true
            )
        }

        val fast = buildAnimePageFull(
            1,
            fastMode = true,
            forceRefresh = true
        )

        startCoreBackgroundWarmup()
        return fast
    }

    private suspend fun buildAnimePageFull(
        page: Int,
        fastMode: Boolean = false,
        forceRefresh: Boolean = false
    ): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList(), false)

        if (!fastMode && !forceRefresh) {
            getCachedHomePage(animeHomeCache, "anime")?.let { return it }
        }

        val queryPlan = if (fastMode) animeSearchQueries.take(2) else animeSearchQueries
        val searchResults = fetchSearchItemsInBatches(
            queryPlan.map { it.query },
            5,
            fastMode,
            continuationSection = "anime"
        )
        if (!fastMode) {
            updateSearchSectionExhaustion(
                "anime",
                animeSearchQueries.map { it.query }
            )
        }

        val movies = mutableListOf<AnimeMovieCandidate>()
        val playlists = mutableListOf<AnimePlaylistCandidate>()

        for (queryIndex in queryPlan.indices) {
            val query = queryPlan[queryIndex]
            val items = searchResults.getOrNull(queryIndex).orEmpty()

            for (item in items) {
                when (item) {
                    is StreamInfoItem -> {
                        if (!query.movieQuery) continue
                        if (item.streamType != StreamType.VIDEO_STREAM) continue
                        if (item.isShortFormContent) continue
                        if (item.duration < 30 * 60L) continue

                        val title = item.name?.trim().orEmpty()
                        val url = item.url?.trim().orEmpty()
                        val uploader = item.uploaderName?.trim().orEmpty()

                        if (title.isBlank() || url.isBlank()) continue
                        if (!isAnimeCandidate(title, uploader)) continue
                        if (containsAny(title, listOf("episode", "ep.", "season"))) continue

                        movies.add(
                            AnimeMovieCandidate(
                                title,
                                url,
                                item.thumbnails.lastOrNull()?.url,
                                animeLanguagePriority(title, uploader, query.languagePriority)
                            )
                        )
                    }

                    is PlaylistInfoItem -> {
                        if (query.movieQuery) continue

                        val title = item.name?.trim().orEmpty()
                        val url = item.url?.trim().orEmpty()
                        val uploader = item.uploaderName?.trim().orEmpty()

                        if (title.isBlank() || url.isBlank()) continue
                        if (!url.contains("playlist?list=", ignoreCase = true)) continue
                        if (!isAnimeCandidate(title, uploader)) continue

                        val seriesTitle = animeSeriesDisplayTitle(title)
                        val seriesKey = normalizeAnimeSeriesKey(seriesTitle)
                        if (seriesKey.isBlank()) continue

                        playlists.add(
                            AnimePlaylistCandidate(
                                title = title,
                                url = url,
                                poster = item.thumbnails.lastOrNull()?.url,
                                uploader = uploader,
                                languagePriority = animeLanguagePriority(
                                    title,
                                    uploader,
                                    query.languagePriority
                                ),
                                seasonNumber = extractAnimeSeasonNumber(title),
                                seriesTitle = seriesTitle,
                                seriesKey = seriesKey,
                                uploaderUrl = item.uploaderUrl,
                                uploaderVerified = item.isUploaderVerified,
                                streamCount = item.streamCount
                            )
                        )
                    }
                }
            }
        }

        animeSourceMovies.clear()
        movies.distinctBy { it.url }.forEach {
            animeSourceMovies[it.url] = it
        }

        val seedPlaylists = playlists.distinctBy { it.url }
        val enrichedSeedPlaylists = if (fastMode) {
            seedPlaylists
        } else {
            enrichAnimePlaylistMetadata(seedPlaylists)
        }
        val relatedPlaylists = if (fastMode) {
            emptyList()
        } else {
            discoverRelatedAnimePlaylists(enrichedSeedPlaylists)
        }
        val enrichedPlaylists = (enrichedSeedPlaylists + relatedPlaylists)
            .distinctBy { it.url }

        animeSourcePlaylists.clear()
        enrichedPlaylists.forEach {
            animeSourcePlaylists[it.url] = it
        }

        val results = buildAnimeHomeResults(
            animeSourceMovies.values.toList(),
            animeSourcePlaylists.values.toList()
        )

        val response = newHomePageResponse(
            listOf(
                HomePageList(
                    "Anime",
                    results.take(FAST_VISIBLE_COUNT),
                    true
                )
            ),
            true
        )

        putCachedHomePage(animeHomeCache, "anime", response, 30 * 60 * 1000L)
        putCachedResponses("anime", results, 30 * 60 * 1000L)
        return response
    }


    private fun animePlaylistSeasonIdentity(
        candidate: AnimePlaylistCandidate
    ): String {
        // An explicit season/part label is more specific than a broad AniList
        // search result that may resolve multiple playlist labels to one Media ID.
        candidate.seasonNumber?.let {
            return "series:${candidate.seriesKey}:season:$it"
        }
        candidate.mediaId?.let { return "media:$it" }
        return "playlist:${candidate.url}"
    }

    private fun animePlaylistCandidatesAreConnected(
        first: AnimePlaylistCandidate,
        second: AnimePlaylistCandidate
    ): Boolean {
        if (first.url == second.url) return true
        if (first.seriesKey.isNotBlank() && first.seriesKey == second.seriesKey) return true

        val firstId = first.mediaId
        val secondId = second.mediaId
        if (firstId == null || secondId == null) return false
        if (firstId == secondId) return true

        if (!isAnimeSeasonFormat(first.mediaFormat) ||
            !isAnimeSeasonFormat(second.mediaFormat)
        ) return false

        return secondId in first.prequelIds ||
            secondId in first.sequelIds ||
            firstId in second.prequelIds ||
            firstId in second.sequelIds
    }

    private fun compareAnimePlaylistChronology(
        first: AnimePlaylistCandidate,
        second: AnimePlaylistCandidate
    ): Int {
        val firstYear = first.startYear ?: first.seasonYear
        val secondYear = second.startYear ?: second.seasonYear

        if (firstYear != null && secondYear != null && firstYear != secondYear) {
            return firstYear.compareTo(secondYear)
        }

        val firstMonth = first.startMonth ?: 0
        val secondMonth = second.startMonth ?: 0
        if (firstMonth != 0 && secondMonth != 0 && firstMonth != secondMonth) {
            return firstMonth.compareTo(secondMonth)
        }

        val firstDay = first.startDay ?: 0
        val secondDay = second.startDay ?: 0
        if (firstDay != 0 && secondDay != 0 && firstDay != secondDay) {
            return firstDay.compareTo(secondDay)
        }

        val firstSequel = second.mediaId != null && second.mediaId in first.sequelIds
        val secondSequel = first.mediaId != null && first.mediaId in second.sequelIds
        if (firstSequel && !secondSequel) return -1
        if (secondSequel && !firstSequel) return 1

        val firstPrequel = second.mediaId != null && second.mediaId in first.prequelIds
        val secondPrequel = first.mediaId != null && first.mediaId in second.prequelIds
        if (firstPrequel && !secondPrequel) return 1
        if (secondPrequel && !firstPrequel) return -1

        if (
            first.seasonNumber != null &&
            second.seasonNumber != null &&
            first.seasonNumber != second.seasonNumber
        ) {
            return first.seasonNumber.compareTo(second.seasonNumber)
        }

        return first.title.compareTo(second.title, ignoreCase = true)
    }

    private fun animePlaylistQualityComparator():
        Comparator<AnimePlaylistCandidate> {
        return compareBy<AnimePlaylistCandidate> { it.languagePriority }
            .thenByDescending { it.uploaderVerified }
            .thenByDescending { it.streamCount }
            .thenByDescending { it.title.length }
    }

    private fun buildAnimeHomeResults(
        rawMovies: List<AnimeMovieCandidate>,
        rawPlaylists: List<AnimePlaylistCandidate>
    ): List<SearchResponse> {
        val movies = rawMovies
            .distinctBy { it.url }
            .groupBy { normalizeAnimeSeriesKey(it.title) }
            .values
            .mapNotNull { duplicates ->
                duplicates.minWithOrNull(
                    compareBy<AnimeMovieCandidate> { it.languagePriority }
                        .thenByDescending { it.title.length }
                )
            }
            .sortedWith(
                compareBy<AnimeMovieCandidate> { it.languagePriority }
                    .thenBy { it.title.lowercase() }
            )

        val playlists = rawPlaylists.distinctBy { it.url }
        val parent = IntArray(playlists.size) { it }

        fun findRoot(value: Int): Int {
            var current = value
            while (parent[current] != current) {
                parent[current] = parent[parent[current]]
                current = parent[current]
            }
            return current
        }

        fun union(first: Int, second: Int) {
            val firstRoot = findRoot(first)
            val secondRoot = findRoot(second)
            if (firstRoot != secondRoot) {
                parent[secondRoot] = firstRoot
            }
        }

        // Group only same-title variants or media linked as prequel/sequel.
        // Sharing a channel name alone is never sufficient to merge two shows.
        for (firstIndex in playlists.indices) {
            for (secondIndex in firstIndex + 1 until playlists.size) {
                if (
                    animePlaylistCandidatesAreConnected(
                        playlists[firstIndex],
                        playlists[secondIndex]
                    )
                ) {
                    union(firstIndex, secondIndex)
                }
            }
        }

        val components = playlists.indices
            .groupBy { findRoot(it) }
            .values
            .map { indexes -> indexes.map { playlists[it] } }

        val seriesCards = mutableListOf<AnimeSeriesCard>()

        for (component in components) {
            val seasonBuckets = component.groupBy {
                animePlaylistSeasonIdentity(it)
            }

            val selectedSeasonCandidates = seasonBuckets.values.mapNotNull { sameSeason ->
                sameSeason.minWithOrNull(animePlaylistQualityComparator())
            }

            val hasExplicitSeasonSequence = component
                .mapNotNull { it.seasonNumber }
                .distinct()
                .size >= 2

            val hasAniListSequence = component.any { candidate ->
                candidate.mediaId != null && (
                    candidate.prequelIds.any { relatedId ->
                        component.any { it.mediaId == relatedId }
                    } ||
                    candidate.sequelIds.any { relatedId ->
                        component.any { it.mediaId == relatedId }
                    }
                )
            }

            val isMultiSeason = selectedSeasonCandidates.size >= 2 &&
                (hasExplicitSeasonSequence || hasAniListSequence)

            if (isMultiSeason) {
                val chronologicalSeasons = selectedSeasonCandidates
                    .sortedWith(Comparator(::compareAnimePlaylistChronology))

                if (chronologicalSeasons.size < 2) continue

                // The selector numbering is chronological: oldest is Season 1.
                // The newest source playlist is kept as the Home card representative.
                val seasonSources = chronologicalSeasons.mapIndexed { index, candidate ->
                    AnimeSeasonSource(
                        season = index + 1,
                        title = candidate.title,
                        url = candidate.url,
                        poster = candidate.poster,
                        languagePriority = candidate.languagePriority
                    )
                }

                val latest = chronologicalSeasons.last()
                val earliest = chronologicalSeasons.first()
                val canonicalTitle = earliest.canonicalTitle
                    ?.takeIf { it.isNotBlank() }
                    ?: latest.canonicalTitle
                        ?.takeIf { it.isNotBlank() }
                    ?: earliest.seriesTitle
                        .takeIf { it.isNotBlank() }
                    ?: latest.seriesTitle

                val mediaIdentity = chronologicalSeasons
                    .mapNotNull { it.mediaId }
                    .distinct()
                    .sorted()
                    .joinToString("-")
                    .takeIf { it.isNotBlank() }

                val identity = mediaIdentity
                    ?.let { "anilist:$it" }
                    ?: "series:${earliest.seriesKey}"

                val rootUrl = encodeAnimeSeriesUrl(
                    AnimeSeriesPayload(
                        title = canonicalTitle,
                        seasons = seasonSources
                    )
                )

                val latestSortKey = (latest.startYear ?: latest.seasonYear ?: 0) * 10000 +
                    (latest.startMonth ?: 0) * 100 +
                    (latest.startDay ?: 0)

                seriesCards.add(
                    AnimeSeriesCard(
                        response = newTvSeriesSearchResponse(
                            latest.title,
                            rootUrl,
                            TvType.TvSeries,
                            fix = false
                        ) {
                            posterUrl = latest.poster
                        },
                        languagePriority = seasonSources.minOf {
                            it.languagePriority
                        },
                        latestSeason = latestSortKey.takeIf { it > 0 }
                            ?: (latest.seasonNumber ?: seasonSources.size),
                        identity = identity
                    )
                )
            } else {
                // A single season remains a regular CloudStream playlist.
                // Duplicate language/channel copies collapse to the best upload.
                val selected = component.minWithOrNull(
                    animePlaylistQualityComparator()
                ) ?: continue

                val latestSortKey = (selected.startYear ?: selected.seasonYear ?: 0) * 10000 +
                    (selected.startMonth ?: 0) * 100 +
                    (selected.startDay ?: 0)

                val identity = selected.mediaId?.let { "anilist:$it" }
                    ?: "series:${selected.seriesKey}"

                seriesCards.add(
                    AnimeSeriesCard(
                        response = newTvSeriesSearchResponse(
                            selected.title,
                            selected.url,
                            TvType.TvSeries
                        ) {
                            posterUrl = selected.poster
                        },
                        languagePriority = selected.languagePriority,
                        latestSeason = latestSortKey,
                        identity = identity
                    )
                )
            }
        }

        val uniqueSeries = seriesCards
            .groupBy { it.identity }
            .values
            .mapNotNull { duplicates ->
                duplicates.minWithOrNull(
                    compareBy<AnimeSeriesCard> { it.languagePriority }
                        .thenByDescending { it.latestSeason }
                )
            }

        val ordered = mutableListOf<SearchResponse>()

        // Language tiers: Hindi, English, Bangla, other. Within each tier: Movie, Series, repeat.
        for (priority in 0..3) {
            val languageMovies = movies.filter { it.languagePriority == priority }
            val languageSeries = uniqueSeries
                .filter { it.languagePriority == priority }
                .sortedWith(
                    compareByDescending<AnimeSeriesCard> { it.latestSeason }
                        .thenBy { it.identity }
                )

            val rowCount = maxOf(languageMovies.size, languageSeries.size)
            for (index in 0 until rowCount) {
                languageMovies.getOrNull(index)?.let { movie ->
                    ordered.add(
                        newMovieSearchResponse(
                            movie.title,
                            movie.url,
                            TvType.Movie
                        ) {
                            posterUrl = movie.poster
                        }
                    )
                }

                languageSeries.getOrNull(index)?.let { series ->
                    ordered.add(series.response)
                }
            }
        }

        return ordered.distinctBy { it.url }
    }

    private fun animeCandidatesFromCachedHome(
        cachedItems: List<SearchResponse>
    ): Pair<List<AnimeMovieCandidate>, List<AnimePlaylistCandidate>> {
        val movies = mutableListOf<AnimeMovieCandidate>()
        val playlists = mutableListOf<AnimePlaylistCandidate>()

        for (item in cachedItems) {
            val groupedPayload = decodeAnimeSeriesUrl(item.url)
            if (groupedPayload != null) {
                val seriesTitle = groupedPayload.title
                val seriesKey = normalizeAnimeSeriesKey(seriesTitle)

                for (season in groupedPayload.seasons) {
                    playlists.add(
                        AnimePlaylistCandidate(
                            title = season.title,
                            url = season.url,
                            poster = season.poster,
                            uploader = "",
                            languagePriority = season.languagePriority,
                            seasonNumber = season.season,
                            seriesTitle = seriesTitle,
                            seriesKey = seriesKey,
                            canonicalTitle = seriesTitle
                        )
                    )
                }
            } else if (item.url.contains("playlist?list=", ignoreCase = true)) {
                val title = item.name?.trim().orEmpty()
                val seriesTitle = animeSeriesDisplayTitle(title)
                val seriesKey = normalizeAnimeSeriesKey(seriesTitle)

                if (title.isNotBlank() && seriesKey.isNotBlank()) {
                    playlists.add(
                        AnimePlaylistCandidate(
                            title = title,
                            url = item.url,
                            poster = item.posterUrl,
                            uploader = "",
                            languagePriority = animeLanguagePriority(title, "", 3),
                            seasonNumber = extractAnimeSeasonNumber(title),
                            seriesTitle = seriesTitle,
                            seriesKey = seriesKey
                        )
                    )
                }
            } else {
                val title = item.name?.trim().orEmpty()
                if (title.isNotBlank() && item.url.isNotBlank()) {
                    movies.add(
                        AnimeMovieCandidate(
                            title = title,
                            url = item.url,
                            poster = item.posterUrl,
                            languagePriority = animeLanguagePriority(title, "", 3)
                        )
                    )
                }
            }
        }

        return movies.distinctBy { it.url } to playlists.distinctBy { it.url }
    }

    /*
     * --------------------------------------------------
     * ANIME NEXT BATCH
     * --------------------------------------------------
     */
    private suspend fun appendAnimeBatch() {
        val current = cachedResponses(
            "anime",
            "anime",
            MAX_CACHED_ITEMS
        )

        val (cachedMovies, cachedPlaylists) = animeCandidatesFromCachedHome(current)
        val knownUrls = mutableSetOf<String>().apply {
            addAll(current.map { it.url })
            addAll(cachedMovies.map { it.url })
            addAll(cachedPlaylists.map { it.url })
            addAll(animeSourceMovies.keys)
            addAll(animeSourcePlaylists.keys)
        }

        val newMovies = mutableListOf<AnimeMovieCandidate>()
        val newPlaylists = mutableListOf<AnimePlaylistCandidate>()

        val nextQueryResults = coroutineScope {
            animeSearchQueries.map { query ->
                async(Dispatchers.IO) {
                    query to fetchNextSearchItemsBatch(
                        "anime",
                        listOf(query.query),
                        1
                    )
                }
            }.awaitAll()
        }

        for ((query, items) in nextQueryResults) {
            for (item in items) {
                when (item) {
                    is StreamInfoItem -> {
                        if (!query.movieQuery) continue
                        if (item.streamType != StreamType.VIDEO_STREAM) continue
                        if (item.isShortFormContent) continue
                        if (item.duration < 30 * 60L) continue

                        val title = item.name?.trim().orEmpty()
                        val url = item.url?.trim().orEmpty()
                        val uploader = item.uploaderName?.trim().orEmpty()

                        if (title.isBlank() || url.isBlank()) continue
                        if (url in knownUrls) continue
                        if (!isAnimeCandidate(title, uploader)) continue
                        if (containsAny(title, listOf("episode", "ep.", "season"))) continue

                        knownUrls.add(url)
                        newMovies.add(
                            AnimeMovieCandidate(
                                title,
                                url,
                                item.thumbnails.lastOrNull()?.url,
                                animeLanguagePriority(title, uploader, query.languagePriority)
                            )
                        )
                    }

                    is PlaylistInfoItem -> {
                        if (query.movieQuery) continue

                        val title = item.name?.trim().orEmpty()
                        val url = item.url?.trim().orEmpty()
                        val uploader = item.uploaderName?.trim().orEmpty()

                        if (title.isBlank() || url.isBlank()) continue
                        if (url in knownUrls) continue
                        if (!url.contains("playlist?list=", ignoreCase = true)) continue
                        if (!isAnimeCandidate(title, uploader)) continue

                        val seriesTitle = animeSeriesDisplayTitle(title)
                        val seriesKey = normalizeAnimeSeriesKey(seriesTitle)
                        if (seriesKey.isBlank()) continue

                        knownUrls.add(url)
                        newPlaylists.add(
                            AnimePlaylistCandidate(
                                title = title,
                                url = url,
                                poster = item.thumbnails.lastOrNull()?.url,
                                uploader = uploader,
                                languagePriority = animeLanguagePriority(
                                    title,
                                    uploader,
                                    query.languagePriority
                                ),
                                seasonNumber = extractAnimeSeasonNumber(title),
                                seriesTitle = seriesTitle,
                                seriesKey = seriesKey,
                                uploaderUrl = item.uploaderUrl,
                                uploaderVerified = item.isUploaderVerified,
                                streamCount = item.streamCount
                            )
                        )
                    }
                }
            }
        }

        updateSearchSectionExhaustion(
            "anime",
            animeSearchQueries.map { it.query }
        )

        if (newMovies.isEmpty() && newPlaylists.isEmpty()) return

        val allMovies = (cachedMovies + animeSourceMovies.values + newMovies)
            .distinctBy { it.url }
        val playlistsToEnrich = (cachedPlaylists + animeSourcePlaylists.values + newPlaylists)
            .distinctBy { it.url }
        val enrichedSeedPlaylists = enrichAnimePlaylistMetadata(playlistsToEnrich)
        val relatedPlaylists = discoverRelatedAnimePlaylists(enrichedSeedPlaylists)
        val allPlaylists = (enrichedSeedPlaylists + relatedPlaylists)
            .distinctBy { it.url }

        animeSourceMovies.clear()
        allMovies.forEach { animeSourceMovies[it.url] = it }

        animeSourcePlaylists.clear()
        allPlaylists.forEach { animeSourcePlaylists[it.url] = it }

        val rebuilt = buildAnimeHomeResults(
            animeSourceMovies.values.toList(),
            animeSourcePlaylists.values.toList()
        )

        if (rebuilt.isEmpty()) return

        putCachedResponses(
            "anime",
            rebuilt.distinctBy { it.url }.take(MAX_CACHED_ITEMS),
            30 * 60 * 1000L
        )
    }

    /*
     * --------------------------------------------------
     * LOAD MULTI-SEASON ANIME PLAYLISTS
     * --------------------------------------------------
     */
    private suspend fun loadGroupedAnimeSeries(
        url: String
    ): LoadResponse {
        val payload = decodeAnimeSeriesUrl(url)
            ?: throw RuntimeException("Invalid Anime season collection")

        val episodes = mutableListOf<Episode>()
        val seenEpisodeIds = mutableSetOf<String>()

        for (seasonSource in payload.seasons.sortedBy { it.season }) {
            val extractor = service.getPlaylistExtractor(seasonSource.url)
            extractor.fetchPage()

            var page = extractor.getInitialPage()
            var seasonEpisodeIndex = 0
            val seasonEpisodes = mutableListOf<Pair<Int, Episode>>()

            fun appendSeasonPage(): Int {
                var added = 0
                for (item in page.items) {
                    val itemUrl = item.url?.trim().orEmpty()
                    if (itemUrl.isBlank()) continue

                    val normalizedUrl = canonicalYouTubeUrl(itemUrl)
                    val videoId = videoIdFromUrl(normalizedUrl) ?: normalizedUrl
                    if (!seenEpisodeIds.add(videoId)) continue

                    seasonEpisodeIndex++
                    val title = item.name?.trim().orEmpty()
                    val episodeNumber = Regex(
                        """(?i)\b(?:episode|ep)\s*\.?\s*(\d{1,4})\b"""
                    ).find(title)
                        ?.groupValues
                        ?.getOrNull(1)
                        ?.toIntOrNull()
                        ?: seasonEpisodeIndex

                    seasonEpisodes.add(
                        episodeNumber to newEpisode(normalizedUrl) {
                            name = title.ifBlank { "Episode $episodeNumber" }
                            season = seasonSource.season
                            episode = episodeNumber
                            posterUrl = item.thumbnails.lastOrNull()?.url
                                ?: seasonSource.poster
                        }
                    )
                    added++
                }
                return added
            }

            appendSeasonPage()

            while (page.hasNextPage()) {
                val nextPage = runCatching {
                    extractor.getPage(page.nextPage)
                }.getOrNull() ?: break

                page = nextPage
                val added = appendSeasonPage()
                if (added == 0) break
            }

            episodes.addAll(
                seasonEpisodes
                    .sortedBy { it.first }
                    .map { it.second }
            )
        }

        if (episodes.isEmpty()) {
            throw RuntimeException("No playable episodes found in the Anime seasons")
        }

        return newTvSeriesLoadResponse(
            payload.title,
            url,
            TvType.TvSeries,
            episodes
        ) {
            posterUrl = payload.seasons
                .maxByOrNull { it.season }
                ?.poster
            tags = listOf("Anime", "YouTube")
            seasonNames = payload.seasons
                .sortedBy { it.season }
                .map { season ->
                    SeasonData(
                        season = season.season,
                        name = null,
                        displaySeason = season.season
                    )
                }
        }
    }

    /*
     * --------------------------------------------------
     * HOME PAGE
     * --------------------------------------------------
     */

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {

        when (request.data) {

            "music_india" ->
                return getIndianMusicPage(
                    page
                )

            "movies" ->
                return getMoviesPage(
                    page
                )

            "hindi_movies" ->
                return getHindiMoviesPage(
                    page
                )

            "live" ->
                return getCuratedLivePage(
                    page
                )

            "religion" ->
                return getReligionPage(
                    page
                )

            "anime" ->
                return getAnimePage(
                    page
                )
        }

        val key =
            request.data

        val cacheSection =
            "generic_" + key

        if (page > 1) {
            return getCachedHomePageChunk(
                cacheSection,
                request.name,
                page
            )
        }

        val cached =
            cachedResponses(
                cacheSection,
                "generic",
                HOME_CACHE_LIMIT
            )

        if (cached.isNotEmpty()) {
            startCoreBackgroundWarmup()

            return newHomePageResponse(
                listOf(
                    HomePageList(
                        request.name,
                        cached.take(FAST_VISIBLE_COUNT),
                        true
                    )
                ),
                true
            )
        }

        val fast =
            buildGenericKioskFast(
                request.data,
                request.name,
                cacheSection
            )

        startCoreBackgroundWarmup()

        return fast
    }

    /*
     * --------------------------------------------------
     * INDIAN MUSIC
     * --------------------------------------------------
     */

    /*
     * --------------------------------------------------
     * FAST HOME + STALE-WHILE-REVALIDATE CACHE
     * --------------------------------------------------
     *
     * CloudStream's getMainPage() returns a snapshot; it has no reliable
     * public API for a plugin to append items to the already-rendered UI
     * after returning. Therefore:
     *
     * 1) Show a small fast snapshot (6 items) on the first ever open.
     * 2) Refresh the complete row in the background.
     * 3) Persist the refreshed row so the next open is immediate.
     * 4) Keep recent older items in the cache so a newly changing feed does
     *    not erase everything at once.
     */
    private companion object {
        const val FAST_VISIBLE_COUNT = 6
        const val HOME_CACHE_LIMIT = 50
        const val MAX_CACHED_ITEMS = 2000
        const val BACKGROUND_BATCH_SIZE = 50
        const val BACKGROUND_REFRESH_COOLDOWN_MS = 15_000L
        const val GENERIC_BACKGROUND_PAGES = 6
        const val CORE_BACKGROUND_START_DELAY_MS = 500L
        const val CACHE_GROWTH_WAIT_MS = 8_000L
        const val MAX_CACHE_GROWTH_WAIT_ATTEMPTS = 4
        const val RELIGION_BACKGROUND_QUERY_BATCH_SIZE = 12
        const val ANIME_SERIES_URL_PREFIX = "movieflickanime://series/"
        const val ANILIST_GRAPHQL_URL = "https://graphql.anilist.co"
        const val ANILIST_QUERY_BATCH_SIZE = 12
        const val ANILIST_REQUEST_TIMEOUT_MS = 8000L
        const val ANILIST_MIN_REQUEST_INTERVAL_MS = 2100L
        const val ANILIST_MIN_TITLE_MATCH_SCORE = 80
        const val ANILIST_MAX_SEASON_HOPS = 3
        const val ANILIST_MAX_RELATED_MEDIA_PER_HOP = 8

        const val WEB_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/131.0.0.0 Safari/537.36"

        const val TVHTML5_USER_AGENT =
            "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version"

        // Starts the four heavy home sections together only after the first
        // visible home content has had a chance to render.
        val CORE_BACKGROUND_STARTED = AtomicBoolean(false)
    }

    private val backgroundRefreshScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val refreshRunning =
        ConcurrentHashMap<String, Boolean>()

    private val refreshLastStarted =
        ConcurrentHashMap<String, Long>()

    /*
     * Fast in-memory cache for repeated navigation.
     * App-level storage helpers from the host application are not part of the
     * plugin compile classpath, so this extension intentionally stays on the
     * library-safe in-memory cache path.
     *
     * Expired snapshots are intentionally still usable: home returns them
     * immediately while a background refresh replaces them.
     */
    private data class CachedResponses(
        val expiresAt: Long,
        val items: List<SearchResponse>
    )

    private val fastContentCache =
        ConcurrentHashMap<String, CachedResponses>()

    // Search continuation state for the four expandable home sections.
    private val searchContinuationCache =
        ConcurrentHashMap<String, org.schabi.newpipe.extractor.Page?>()

    // A missing cursor is ambiguous until a search query is explicitly marked
    // exhausted. Keep terminal state so later scroll requests do not restart
    // the same completed search page.
    private val exhaustedSearchQueries =
        ConcurrentHashMap.newKeySet<String>()

    private val exhaustedSearchSections =
        ConcurrentHashMap.newKeySet<String>()

    private val religionContinuationOffset =
        AtomicInteger(0)

    // Kiosk continuation state for Movie Trailers.
    private val genericContinuationCache =
        ConcurrentHashMap<String, org.schabi.newpipe.extractor.Page?>()

    // Prevents two background 50-item batches for the same section from
    // running at the same time.
    private val sectionBatchRunning =
        ConcurrentHashMap<String, Boolean>()

    private fun updateSearchContinuation(
        section: String,
        query: String,
        nextPage: org.schabi.newpipe.extractor.Page?
    ) {
        val key = "$section|${query.trim()}"
        if (nextPage != null) {
            searchContinuationCache[key] = nextPage
            exhaustedSearchQueries.remove(key)
            exhaustedSearchSections.remove(section)
        } else {
            searchContinuationCache.remove(key)
            exhaustedSearchQueries.add(key)
        }
    }

    private fun updateSearchSectionExhaustion(
        section: String,
        queries: List<String>
    ) {
        val cleanQueries = queries.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (cleanQueries.isNotEmpty() &&
            cleanQueries.all { "$section|$it" in exhaustedSearchQueries }
        ) {
            exhaustedSearchSections.add(section)
        } else {
            exhaustedSearchSections.remove(section)
        }
    }

    private fun canLoadMoreSearchResults(section: String): Boolean {
        return isExpandableSection(section) && section !in exhaustedSearchSections
    }

    private fun cachedResponses(
        section: String,
        kind: String,
        limit: Int = HOME_CACHE_LIMIT
    ): List<SearchResponse> {
        // Stale-while-revalidate: a usable old snapshot is always preferable
        // to an empty screen. The caller separately schedules a refresh.
        val cached = fastContentCache[section] ?: return emptyList()
        return cached.items.take(limit)
    }

    private fun putCachedResponses(
        section: String,
        items: List<SearchResponse>,
        ttlMs: Long
    ) {
        if (items.isEmpty()) return
        val uniqueItems = items.distinctBy { it.url }
        val retainedItems =
            if (section == "anime" || section == "religion") {
                // These two categories keep growing through provider continuations.
                uniqueItems
            } else {
                uniqueItems.take(MAX_CACHED_ITEMS)
            }

        fastContentCache[section] = CachedResponses(
            expiresAt = System.currentTimeMillis() + ttlMs,
            items = retainedItems
        )
    }

    private fun scheduleBackgroundRefresh(
        section: String,
        job: suspend () -> Unit
    ) {
        val now = System.currentTimeMillis()
        val last = refreshLastStarted[section] ?: 0L

        if (now - last < BACKGROUND_REFRESH_COOLDOWN_MS) return
        if (refreshRunning.putIfAbsent(section, true) != null) return

        refreshLastStarted[section] = now

        backgroundRefreshScope.launch {
            try {
                job()
            } catch (_: Exception) {
                // Background refresh must never break the visible home page.
            } finally {
                refreshRunning.remove(section)
            }
        }
    }

    private suspend fun getCachedHomePageChunk(
        section: String,
        title: String,
        page: Int
    ): HomePageResponse {

        if (page <= 1) {
            return newHomePageResponse(emptyList(), false)
        }

        var all = cachedResponses(section, section, MAX_CACHED_ITEMS)
        val start = (page - 1) * FAST_VISIBLE_COUNT
        var waitAttempts = 0

        if (
            canLoadMoreSearchResults(section) &&
            start + FAST_VISIBLE_COUNT * 2 >= all.size
        ) {
            scheduleNextSectionBatch(section)
        }

        // Wait for continuation work instead of treating a slow batch as
        // the final page. Empty/filtered batches advance to the next source page.
        while (
            start >= all.size &&
            canLoadMoreSearchResults(section) &&
            waitAttempts < MAX_CACHE_GROWTH_WAIT_ATTEMPTS
        ) {
            if (!sectionBatchRunning.containsKey(section)) {
                scheduleNextSectionBatch(section)
            }

            val deadline = System.currentTimeMillis() + CACHE_GROWTH_WAIT_MS
            while (
                System.currentTimeMillis() < deadline &&
                start >= all.size &&
                canLoadMoreSearchResults(section)
            ) {
                all = cachedResponses(section, section, MAX_CACHED_ITEMS)
                if (start < all.size || !sectionBatchRunning.containsKey(section)) break
                kotlinx.coroutines.delay(100L)
            }

            all = cachedResponses(section, section, MAX_CACHED_ITEMS)
            waitAttempts++
        }

        if (all.isEmpty() || start >= all.size) {
            val canContinue = canLoadMoreSearchResults(section)
            return newHomePageResponse(emptyList(), canContinue)
        }

        val chunk = all.drop(start).take(FAST_VISIBLE_COUNT)
        val hasMore =
            start + chunk.size < all.size ||
                canLoadMoreSearchResults(section)

        return newHomePageResponse(
            listOf(HomePageList(title, chunk, hasMore)),
            hasMore
        )
    }

    private suspend fun getIndianMusicPage(
        page: Int
    ): HomePageResponse {
        if (page > 1) {
            return getCachedHomePageChunk(
                "music",
                "Trending Music Videos",
                page
            )
        }

        val cached =
            cachedResponses("music", "movie")

        if (cached.isNotEmpty()) {
            startCoreBackgroundWarmup()

            return newHomePageResponse(
                listOf(
                    HomePageList(
                        "Trending Music Videos",
                        cached.take(FAST_VISIBLE_COUNT),
                        true
                    )
                ),
                true
            )
        }

        // No cache: use the smallest fast path and immediately refresh in background.
        val fast =
            buildIndianMusicPageFull(
                page = 1,
                fastMode = true,
                forceRefresh = true
            )

        startCoreBackgroundWarmup()

        return fast
    }

    private suspend fun buildIndianMusicPageFull(
        page: Int,
        fastMode: Boolean = false,
        forceRefresh: Boolean = false
    ): HomePageResponse {

        if (page > 1) {
            return newHomePageResponse(
                emptyList(),
                false
            )
        }

        if (!fastMode && !forceRefresh) {
            getCachedHomePage(
                musicHomeCache,
                "music"
            )?.let {
                return it
            }
        }

        val candidates =
            mutableListOf<Pair<Int, StreamInfoItem>>()

        val seenUrls =
            mutableSetOf<String>()

        for (
            items in fetchSearchItemsInBatches(
                indianMusicQueries,
                6,
                fastMode,
                continuationSection = "music"
            )
        ) {
            for (item in items) {
                if (item !is StreamInfoItem) continue
                if (!isMusicVideoCandidate(item)) continue

                val url =
                    item.url
                        ?.trim()
                        ?: continue

                if (
                    url.isBlank() ||
                    !seenUrls.add(url)
                ) {
                    continue
                }

                candidates.add(
                    musicVideoScore(item) to item
                )
            }
        }

        val resultLimit =
            if (fastMode) FAST_VISIBLE_COUNT else HOME_CACHE_LIMIT

        val selected =
            candidates
                .sortedByDescending {
                    it.first
                }
                .take(resultLimit)

        val results =
            selected.mapNotNull { (_, item) ->
                val title =
                    item.name
                        ?.trim()
                        ?: return@mapNotNull null

                val url =
                    item.url
                        ?.trim()
                        ?: return@mapNotNull null

                if (
                    title.isBlank() ||
                    url.isBlank()
                ) {
                    return@mapNotNull null
                }

                newMovieSearchResponse(
                    title,
                    url,
                    TvType.Movie
                ) {
                    posterUrl =
                        item.thumbnails
                            .lastOrNull()
                            ?.url
                            ?.takeIf {
                                it.isNotBlank()
                            }
                }
            }

        val response =
            newHomePageResponse(
                listOf(
                    HomePageList(
                        "Trending Music Videos",
                        results.take(FAST_VISIBLE_COUNT),
                        true
                    )
                ),
                true
            )

        // Fresh content stays available for a generous window; background refresh
        // keeps it current without making the next open wait for YouTube.
        putCachedHomePage(
            musicHomeCache,
            "music",
            response,
            30 * 60 * 1000L
        )

        putCachedResponses(
            "music",
            results,
            30 * 60 * 1000L
        )

        return response
    }

    /*
     * --------------------------------------------------
     * MOVIES
     * --------------------------------------------------
     */


    private suspend fun getMoviesPage(page: Int): HomePageResponse {
        if (page > 1) {
            return getCachedHomePageChunk(
                "movies",
                "Movies",
                page
            )
        }

        val cached = cachedResponses("movies", "movie")
        if (cached.isNotEmpty()) {
            startCoreBackgroundWarmup()
            return newHomePageResponse(
                listOf(
                    HomePageList(
                        "Movies",
                        cached.take(FAST_VISIBLE_COUNT),
                        true
                    )
                ),
                true
            )
        }

        val fast =
            buildMoviesPageFull(
                1,
                fastMode = true,
                forceRefresh = true
            )

        startCoreBackgroundWarmup()

        return fast
    }

    private suspend fun buildMoviesPageFull(
        page: Int,
        fastMode: Boolean = false,
        forceRefresh: Boolean = false
    ): HomePageResponse {

        if (page > 1) {

            return newHomePageResponse(
                emptyList(),
                false
            )
        }

        if (!fastMode && !forceRefresh) {
            getCachedHomePage(
                movieHomeCache,
                "movies"
            )?.let {
                return it
            }
        }

        val results =
            mutableListOf<SearchResponse>()

        val resultLimit = if (fastMode) FAST_VISIBLE_COUNT else HOME_CACHE_LIMIT

        val seenUrls =
            mutableSetOf<String>()

        for (
            items in fetchSearchItemsInBatches(
                movieQueries,
                5,
                fastMode,
                continuationSection = "movies"
            )
        ) {

            if (results.size >= resultLimit) {
                break
            }

            for (item in items) {

                if (results.size >= resultLimit) {
                    break
                }

                if (
                    item !is StreamInfoItem
                ) {
                    continue
                }

                if (
                    item.streamType !=
                    StreamType.VIDEO_STREAM
                ) {
                    continue
                }

                if (
                    item.isShortFormContent
                ) {
                    continue
                }

                val url =
                    item.url
                        ?.trim()
                        ?: continue

                if (
                    url.isBlank() ||
                    !seenUrls.add(url)
                ) {
                    continue
                }

                val title =
                    item.name
                        ?.trim()
                        ?: continue

                if (
                    title.isBlank()
                ) {
                    continue
                }

                if (
                    containsAny(
                        title,
                        bangladeshKeywords
                    )
                ) {
                    continue
                }

                val uploader =
                    item.uploaderName
                        ?.trim()
                        ?: ""

                if (
                    containsAny(
                        uploader,
                        bangladeshKeywords
                    )
                ) {
                    continue
                }

                results.add(
                    newMovieSearchResponse(
                        title,
                        url,
                        TvType.Movie
                    ) {

                        posterUrl =
                            item.thumbnails
                                .lastOrNull()
                                ?.url
                                ?.takeIf {
                                    it.isNotBlank()
                                }
                    }
                )
            }
        }

        val response =
            newHomePageResponse(
                listOf(
                    HomePageList(
                        "Movies",
                        results.take(FAST_VISIBLE_COUNT),
                        true
                    )
                ),
                true
            )

        putCachedHomePage(
            movieHomeCache,
            "movies",
            response,
            20 * 60 * 1000L
        )

        putCachedResponses("movies", results, 20 * 60 * 1000L)

        return response
    }

    /*
     * --------------------------------------------------
     * HINDI MOVIES
     * --------------------------------------------------
     */

    private fun looksLikeNonMovieUpload(
        title: String
    ): Boolean {

        val t =
            title.lowercase()

        return listOf(
            "trailer",
            "teaser",
            "scene",
            "scenes",
            "clip",
            "short",
            "song",
            "lyric",
            "lyrics",
            "review",
            "reaction",
            "interview",
            "recap",
            "explained",
            "promo",
            "making"
        ).any {
            t.contains(it)
        }
    }

    private fun scoreHindiMovie(
        title: String,
        uploader: String
    ): Int {

        val t =
            "$title $uploader"
                .lowercase()

        var score = 100

        /*
         * South Indian priority.
         */

        if (
            listOf(
                "south",
                "tamil",
                "telugu",
                "kannada",
                "malayalam"
            ).any {
                t.contains(it)
            }
        ) {
            score += 90
        }

        if (
            t.contains("hindi dubbed") ||
            t.contains("hindi dub")
        ) {
            score += 80
        }

        /*
         * Popularity.
         */

        if (
            t.contains("blockbuster")
        ) {
            score += 60
        }

        if (
            t.contains("superhit") ||
            t.contains("super hit")
        ) {
            score += 45
        }

        /*
         * Action.
         */

        if (
            t.contains("action")
        ) {
            score += 35
        }

        /*
         * Full movie.
         */

        if (
            t.contains("full movie") ||
            t.contains("full film")
        ) {
            score += 35
        }

        /*
         * Recent / new.
         */

        if (
            t.contains("new release") ||
            t.contains("new released") ||
            t.contains("latest")
        ) {
            score += 25
        }

        if (
            t.contains("2026")
        ) {
            score += 20
        }

        /*
         * Goldmines signal.
         */

        if (
            t.contains("goldmines")
        ) {
            score += 25
        }

        /*
         * Official.
         */

        if (
            t.contains("official")
        ) {
            score += 20
        }

        return score
    }


    private suspend fun getHindiMoviesPage(page: Int): HomePageResponse {
        if (page > 1) {
            return getCachedHomePageChunk(
                "hindi_movies",
                "Hindi Movies",
                page
            )
        }

        val cached = cachedResponses("hindi_movies", "movie")
        if (cached.isNotEmpty()) {
            startCoreBackgroundWarmup()
            return newHomePageResponse(
                listOf(
                    HomePageList(
                        "Hindi Movies",
                        cached.take(FAST_VISIBLE_COUNT),
                        true
                    )
                ),
                true
            )
        }

        val fast =
            buildHindiMoviesPageFull(
                1,
                fastMode = true,
                forceRefresh = true
            )

        startCoreBackgroundWarmup()

        return fast
    }

    private suspend fun buildHindiMoviesPageFull(
        page: Int,
        fastMode: Boolean = false,
        forceRefresh: Boolean = false
    ): HomePageResponse {

        if (page > 1) {

            return newHomePageResponse(
                emptyList(),
                false
            )
        }

        if (!fastMode && !forceRefresh) {
            getCachedHomePage(
                movieHomeCache,
                "hindi_movies"
            )?.let {
                return it
            }
        }

        val candidates =
            mutableListOf<SearchResponse>()

        val resultLimit = if (fastMode) FAST_VISIBLE_COUNT else HOME_CACHE_LIMIT

        val scores =
            mutableMapOf<String, Int>()

        val seenUrls =
            mutableSetOf<String>()

        for (
            items in fetchSearchItemsInBatches(
                hindiMovieQueries,
                6,
                fastMode,
                continuationSection = "hindi_movies"
            )
        ) {

            for (item in items) {

                if (
                    item !is StreamInfoItem
                ) {
                    continue
                }

                if (
                    item.streamType !=
                    StreamType.VIDEO_STREAM
                ) {
                    continue
                }

                if (
                    item.isShortFormContent
                ) {
                    continue
                }

                val url =
                    item.url
                        ?.trim()
                        ?: continue

                if (
                    url.isBlank() ||
                    !seenUrls.add(url)
                ) {
                    continue
                }

                val title =
                    item.name
                        ?.trim()
                        ?: continue

                if (
                    title.isBlank()
                ) {
                    continue
                }

                val uploader =
                    item.uploaderName
                        ?.trim()
                        ?: ""

                val combined =
                    "$title $uploader"

                if (
                    containsAny(
                        combined,
                        bangladeshKeywords
                    )
                ) {
                    continue
                }

                if (
                    looksLikeNonMovieUpload(
                        title
                    )
                ) {
                    continue
                }

                val response =
                    newMovieSearchResponse(
                        title,
                        url,
                        TvType.Movie
                    ) {

                        posterUrl =
                            item.thumbnails
                                .lastOrNull()
                                ?.url
                                ?.takeIf {
                                    it.isNotBlank()
                                }
                    }

                candidates.add(
                    response
                )

                scores[url] =
                    scoreHindiMovie(
                        title,
                        uploader
                    )
            }
        }

        val ranked =
            candidates
                .sortedByDescending {
                    scores[it.url] ?: 0
                }

        /*
         * First 12 stay relatively stable.
         * Remaining results rotate every 15 minutes.
         *
         * This keeps popular movies near the front while
         * allowing newer/random results to enter the row.
         */

        val fixedCount =
            12.coerceAtMost(
                ranked.size
            )

        val fixed =
            ranked.take(
                fixedCount
            )

        val rotating =
            ranked
                .drop(fixedCount)
                .toMutableList()

        val rotationBucket =
            System.currentTimeMillis() /
                (15 * 60 * 1000L)

        rotating.shuffle(
            java.util.Random(
                (
                    "hindi_movies".hashCode()
                        .toLong()
                        shl 32
                ) xor rotationBucket
            )
        )

        val finalResults =
            (
                fixed + rotating
                ).take(resultLimit)

        val response =
            newHomePageResponse(
                listOf(
                    HomePageList(
                        "Hindi Movies",
                        finalResults.take(FAST_VISIBLE_COUNT),
                        true
                    )
                ),
                true
            )

        putCachedHomePage(
            movieHomeCache,
            "hindi_movies",
            response,
            15 * 60 * 1000L
        )

        putCachedResponses("hindi_movies", candidates, 15 * 60 * 1000L)

        return response
    }

    /*
     * --------------------------------------------------
     * CORE BACKGROUND HOME LOADER
     * --------------------------------------------------
     *
     * After the first visible home content is returned, search-backed
     * sections are refreshed in the background. Each expandable section
     * grows independently in 50-item batches.
     */
    private fun startCoreBackgroundWarmup() {

        if (
            !CORE_BACKGROUND_STARTED.compareAndSet(
                false,
                true
            )
        ) {
            return
        }

        backgroundRefreshScope.launch {

            kotlinx.coroutines.delay(
                CORE_BACKGROUND_START_DELAY_MS
            )

            scheduleBackgroundRefresh("anime") {
                buildAnimePageFull(
                    page = 1,
                    fastMode = false,
                    forceRefresh = true
                )
            }

            scheduleBackgroundRefresh("music") {
                buildIndianMusicPageFull(
                    page = 1,
                    fastMode = false,
                    forceRefresh = true
                )
            }

            scheduleBackgroundRefresh("movies") {
                buildMoviesPageFull(
                    page = 1,
                    fastMode = false,
                    forceRefresh = true
                )
            }

            scheduleBackgroundRefresh("hindi_movies") {
                buildHindiMoviesPageFull(
                    page = 1,
                    fastMode = false,
                    forceRefresh = true
                )
            }
        }
    }

    private fun isExpandableSection(
        section: String
    ): Boolean {

        return section == "anime" ||
            section == "religion" ||
            section == "music" ||
            section == "movies" ||
            section == "hindi_movies"
    }

    private fun scheduleNextSectionBatch(
        section: String
    ) {

        if (!isExpandableSection(section)) {
            return
        }

        if (
            sectionBatchRunning.putIfAbsent(
                section,
                true
            ) != null
        ) {
            return
        }

        backgroundRefreshScope.launch {

            try {

                when (section) {

                    "music" ->
                        appendIndianMusicBatch()

                    "movies" ->
                        appendMoviesBatch()

                    "hindi_movies" ->
                        appendHindiMoviesBatch()

                    "anime" ->
                        appendAnimeBatch()

                    "religion" ->
                        appendReligionBatch()
                }

            } catch (_: Exception) {
                // Background pagination must never break the visible UI.
            } finally {
                sectionBatchRunning.remove(
                    section
                )
            }
        }
    }

    /*
     * --------------------------------------------------
     * SEARCH PAGE CONTINUATION
     * --------------------------------------------------
     */
    private suspend fun fetchNextSearchItemsBatch(
        section: String,
        queries: List<String>,
        batchSize: Int
    ): List<InfoItem> {

        val cleanQueries = queries.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (cleanQueries.isEmpty()) return emptyList()

        val results = mutableListOf<InfoItem>()

        for (batch in cleanQueries.chunked(batchSize)) {
            val batchResults = coroutineScope {
                batch.map { query ->
                    async(Dispatchers.IO) {
                        withTimeoutOrNull(8_000L) {
                            runCatching {
                                val key = "$section|$query"
                                if (key in exhaustedSearchQueries) {
                                    return@runCatching emptyList<InfoItem>()
                                }

                                val extractor = service.getSearchExtractor(query)
                                val next = searchContinuationCache[key]

                                if (next == null) {
                                    // Recover a first page missed during warmup.
                                    extractor.fetchPage()
                                    val initialPage = extractor.initialPage
                                    updateSearchContinuation(section, query, initialPage.nextPage)
                                    initialPage.items.toList()
                                } else {
                                    val nextPage = extractor.getPage(next)
                                    updateSearchContinuation(section, query, nextPage.nextPage)
                                    nextPage.items.toList()
                                }
                            }.getOrElse { emptyList() }
                        } ?: emptyList()
                    }
                }.awaitAll()
            }
            results.addAll(batchResults.flatten())
        }

        return results
    }

    /*
                                     * If the initial background build did not
                                     * get a continuation, initialize it and
                                     * immediately request the second page.
                                     */
                                    if (next == null) {

                                        extractor.fetchPage()

                                        next =
                                            extractor
                                                .initialPage
                                                .nextPage
                                    }

                                    if (next == null) {
                                        return@runCatching emptyList<InfoItem>()
                                    }

                                    val page =
                                        extractor.getPage(
                                            next
                                        )

                                    if (page.nextPage != null) {
                                        searchContinuationCache[
                                            key
                                        ] = page.nextPage
                                    } else {
                                        searchContinuationCache.remove(key)
                                    }

                                    page.items.toList()

                                }.getOrElse {
                                    emptyList()
                                }

                            } ?: emptyList()

                        }
                    }.awaitAll()
                }

            results.addAll(
                batchResults.flatten()
            )
        }

        return results
    }

    /*
     * --------------------------------------------------
     * MUSIC NEXT 50
     * --------------------------------------------------
     */
    private suspend fun appendIndianMusicBatch() {

        val current =
            cachedResponses(
                "music",
                "movie",
                MAX_CACHED_ITEMS
            )

        val seenUrls =
            current
                .mapNotNull {
                    it.url
                }
                .toMutableSet()

        val nextItems =
            fetchNextSearchItemsBatch(
                "music",
                indianMusicQueries,
                6
            )

        val candidates =
            nextItems
                .filterIsInstance<StreamInfoItem>()
                .filter {
                    isMusicVideoCandidate(it)
                }
                .mapNotNull { item ->

                    val url =
                        item.url
                            ?.trim()
                            ?: return@mapNotNull null

                    if (
                        url.isBlank() ||
                        !seenUrls.add(url)
                    ) {
                        return@mapNotNull null
                    }

                    val title =
                        item.name
                            ?.trim()
                            ?: return@mapNotNull null

                    if (title.isBlank()) {
                        return@mapNotNull null
                    }

                    newMovieSearchResponse(
                        title,
                        url,
                        TvType.Movie
                    ) {

                        posterUrl =
                            item
                                .thumbnails
                                .lastOrNull()
                                ?.url
                    }
                }

        if (candidates.isEmpty()) {
            return
        }

        val merged =
            (
                current +
                    candidates
                )
                .distinctBy {
                    it.url
                }

        putCachedResponses(
            "music",
            merged,
            30 * 60 * 1000L
        )
    }

    /*
     * --------------------------------------------------
     * MOVIES NEXT 50
     * --------------------------------------------------
     */
    private suspend fun appendMoviesBatch() {

        val current =
            cachedResponses(
                "movies",
                "movie",
                MAX_CACHED_ITEMS
            )

        val seenUrls =
            current
                .mapNotNull {
                    it.url
                }
                .toMutableSet()

        val nextItems =
            fetchNextSearchItemsBatch(
                "movies",
                movieQueries,
                5
            )

        val newResults =
            mutableListOf<SearchResponse>()

        for (
            item in nextItems
        ) {

            if (
                item !is StreamInfoItem
            ) {
                continue
            }

            if (
                item.streamType !=
                    StreamType.VIDEO_STREAM
            ) {
                continue
            }

            if (
                item.isShortFormContent
            ) {
                continue
            }

            val url =
                item.url
                    ?.trim()
                    ?: continue

            if (
                url.isBlank() ||
                !seenUrls.add(url)
            ) {
                continue
            }

            val title =
                item.name
                    ?.trim()
                    ?: continue

            if (title.isBlank()) {
                continue
            }

            if (
                containsAny(
                    title,
                    bangladeshKeywords
                )
            ) {
                continue
            }

            val uploader =
                item
                    .uploaderName
                    ?.trim()
                    ?: ""

            if (
                containsAny(
                    uploader,
                    bangladeshKeywords
                )
            ) {
                continue
            }

            newResults.add(
                newMovieSearchResponse(
                    title,
                    url,
                    TvType.Movie
                ) {

                    posterUrl =
                        item
                            .thumbnails
                            .lastOrNull()
                            ?.url
                }
            )

            if (
                newResults.size >=
                    BACKGROUND_BATCH_SIZE
            ) {
                break
            }
        }

        if (newResults.isEmpty()) {
            return
        }

        putCachedResponses(
            "movies",
            (
                current +
                    newResults
                ).distinctBy {
                    it.url
                },
            20 * 60 * 1000L
        )
    }

    /*
     * --------------------------------------------------
     * HINDI MOVIES NEXT 50
     * --------------------------------------------------
     */
    private suspend fun appendHindiMoviesBatch() {

        val current =
            cachedResponses(
                "hindi_movies",
                "movie",
                MAX_CACHED_ITEMS
            )

        val seenUrls =
            current
                .mapNotNull {
                    it.url
                }
                .toMutableSet()

        val nextItems =
            fetchNextSearchItemsBatch(
                "hindi_movies",
                hindiMovieQueries,
                6
            )

        val candidatePairs =
            mutableListOf<Pair<SearchResponse, Int>>()

        for (
            item in nextItems
        ) {

            if (
                item !is StreamInfoItem
            ) {
                continue
            }

            if (
                item.streamType !=
                    StreamType.VIDEO_STREAM
            ) {
                continue
            }

            if (
                item.isShortFormContent
            ) {
                continue
            }

            val url =
                item.url
                    ?.trim()
                    ?: continue

            if (
                url.isBlank() ||
                !seenUrls.add(url)
            ) {
                continue
            }

            val title =
                item.name
                    ?.trim()
                    ?: continue

            if (title.isBlank()) {
                continue
            }

            val uploader =
                item
                    .uploaderName
                    ?.trim()
                    ?: ""

            val combined =
                "$title $uploader"

            if (
                containsAny(
                    combined,
                    bangladeshKeywords
                )
            ) {
                continue
            }

            if (
                looksLikeNonMovieUpload(
                    title
                )
            ) {
                continue
            }

            val response =
                newMovieSearchResponse(
                    title,
                    url,
                    TvType.Movie
                ) {

                    posterUrl =
                        item
                            .thumbnails
                            .lastOrNull()
                            ?.url
                }

            candidatePairs.add(
                response to
                    scoreHindiMovie(
                        title,
                        uploader
                    )
            )

            if (
                candidatePairs.size >=
                    BACKGROUND_BATCH_SIZE
            ) {
                break
            }
        }

        if (candidatePairs.isEmpty()) {
            return
        }

        val merged =
            (
                current +
                    candidatePairs
                        .sortedByDescending {
                            it.second
                        }
                        .map {
                            it.first
                        }
                )
                .distinctBy {
                    it.url
                }

        putCachedResponses(
            "hindi_movies",
            merged,
            15 * 60 * 1000L
        )
    }

    /*
     * --------------------------------------------------
     * MOVIE TRAILERS NEXT 50
     * --------------------------------------------------
     */
    private suspend fun appendGenericKioskBatch(
        kioskId: String,
        sectionName: String,
        cacheSection: String
    ) {

        val current =
            cachedResponses(
                cacheSection,
                "generic",
                MAX_CACHED_ITEMS
            )

        val extractor =
            try {
                getKioskExtractor(
                    kioskId
                )
            } catch (_: Exception) {
                return
            }

        var next =
            genericContinuationCache[
                kioskId
            ]

        if (next == null) {

            try {
                extractor.fetchPage()
                next =
                    extractor
                        .initialPage
                        .nextPage
            } catch (_: Exception) {
                return
            }
        }

        if (next == null) {
            return
        }

        val collected =
            mutableListOf<SearchResponse>()

        var currentPage =
            next

        repeat(
            GENERIC_BACKGROUND_PAGES
        ) {

            val pageData =
                try {
                    extractor.getPage(
                        currentPage
                    )
                } catch (_: Exception) {
                    return@repeat
                }

            collected.addAll(
                pageData.items.map {
                    it.toSearchResponse()
                }
            )

            if (pageData.nextPage != null) {
                genericContinuationCache[
                    kioskId
                ] = pageData.nextPage
            } else {
                genericContinuationCache.remove(kioskId)
            }

            val following =
                pageData.nextPage
                    ?: return@repeat

            currentPage =
                following
        }

        if (collected.isEmpty()) {
            return
        }

        putCachedResponses(
            cacheSection,
            (
                current +
                    collected
                ).distinctBy {
                    it.url
                },
            15 * 60 * 1000L
        )
    }

    /*
     * --------------------------------------------------
     * LIVE
     * --------------------------------------------------
     */


    private suspend fun getCuratedLivePage(page: Int): HomePageResponse {
        if (page > 1) {
            return getCachedHomePageChunk(
                "live",
                "Live",
                page
            )
        }

        val cached = cachedResponses("live", "live")
        if (cached.isNotEmpty()) {
            scheduleBackgroundRefresh("live") {
                buildCuratedLivePageFull(1, fastMode = false, forceRefresh = true)
            }
            return newHomePageResponse(
                listOf(HomePageList("Live", cached.take(FAST_VISIBLE_COUNT), cached.size > FAST_VISIBLE_COUNT)),
                false
            )
        }

        val fast = getCuratedLiveFastPage()
        scheduleBackgroundRefresh("live") {
            buildCuratedLivePageFull(1, fastMode = false, forceRefresh = true)
        }
        return fast
    }

    private suspend fun getCuratedLiveFastPage(): HomePageResponse {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()

        val found =
            withTimeoutOrNull(1_800L) {
                coroutineScope {
                    allowedLiveChannels
                        .take(12)
                        .map { channel ->
                            async(Dispatchers.IO) {
                                withTimeoutOrNull(1_400L) {
                                    runCatching {
                                        val extractor =
                                            service.getSearchExtractor("$channel live")

                                        extractor.fetchPage()

                                        selectOldestLiveForChannel(
                                            channel,
                                            extractor.initialPage.items.toList()
                                        )
                                    }.getOrNull()
                                }
                            }
                        }
                        .awaitAll()
                }
            } ?: emptyList()

        found.filterNotNull().forEach { selected ->
            val url = selected.url?.trim() ?: return@forEach
            val title = selected.name?.trim() ?: return@forEach
            if (url.isBlank() || title.isBlank() || !seen.add(url)) return@forEach

            results.add(
                newMovieSearchResponse(title, url, TvType.Live) {
                    posterUrl =
                        selected
                            .uploaderAvatars
                            .lastOrNull()
                            ?.url
                            ?.takeIf {
                                it.isNotBlank()
                            }
                            ?: selected.thumbnails
                                .lastOrNull()
                                ?.url
                }
            )

            if (results.size >= FAST_VISIBLE_COUNT) return@forEach
        }

        return newHomePageResponse(
            listOf(HomePageList("Live", results.take(FAST_VISIBLE_COUNT), true)),
            true
        )
    }

    private suspend fun buildCuratedLivePageFull(
        page: Int,
        fastMode: Boolean = false,
        forceRefresh: Boolean = false
    ): HomePageResponse {

        if (page > 1) {

            return newHomePageResponse(
                emptyList(),
                false
            )
        }

        if (!fastMode && !forceRefresh) {
            getCachedHomePage(
                liveHomeCache,
                "live"
            )?.let {
                return it
            }
        }

        val results =
            mutableListOf<SearchResponse>()

        val seenUrls =
            mutableSetOf<String>()

        /*
         * Live status is checked in small parallel batches.
         *
         * Cache = 60 seconds.
         */

        for (
            batch in allowedLiveChannels.chunked(
                8
            )
        ) {

            val found =
                coroutineScope {

                    batch.map { channel ->

                        async(
                            Dispatchers.IO
                        ) {

                            withTimeoutOrNull(
                                8_000L
                            ) {

                                try {

                                    val extractor =
                                        service.getSearchExtractor(
                                            "$channel live"
                                        )

                                    extractor.fetchPage()

                                    selectOldestLiveForChannel(
                                        channel,
                                        extractor
                                            .initialPage
                                            .items
                                    )

                                } catch (
                                    _: Exception
                                ) {

                                    null
                                }

                            }
                        }

                    }.awaitAll()
                }

            for (
                selected in found.filterNotNull()
            ) {

                val url =
                    selected.url
                        ?.trim()
                        ?: continue

                if (
                    url.isBlank() ||
                    !seenUrls.add(url)
                ) {
                    continue
                }

                val title =
                    selected.name
                        ?.trim()
                        ?: continue

                if (
                    title.isBlank()
                ) {
                    continue
                }

                results.add(
                    newMovieSearchResponse(
                        title,
                        url,
                        TvType.Live
                    ) {

                        posterUrl =
                            selected
                                .uploaderAvatars
                                .lastOrNull()
                                ?.url
                                ?.takeIf {
                                    it.isNotBlank()
                                }
                                ?: selected
                                    .thumbnails
                                    .lastOrNull()
                                    ?.url
                    }
                )
            }
        }

        val response =
            newHomePageResponse(
                listOf(
                    HomePageList(
                        "Live",
                        results.take(FAST_VISIBLE_COUNT),
                        true
                    )
                ),
                true
            )

        putCachedHomePage(
            liveHomeCache,
            "live",
            response,
            60 * 1000L
        )

        putCachedResponses("live", results, 60 * 1000L)

        return response
    }

    /*
     * --------------------------------------------------
     * OLDEST LIVE
     * --------------------------------------------------
     */

    private fun selectOldestLiveForChannel(
        allowedChannel: String,
        items: List<InfoItem>
    ): StreamInfoItem? {

        val candidates =
            mutableListOf<StreamInfoItem>()

        for (item in items) {

            if (
                item !is StreamInfoItem
            ) {
                continue
            }

            if (
                item.streamType !=
                StreamType.LIVE_STREAM
            ) {
                continue
            }

            val uploader =
                item.uploaderName
                    ?.trim()
                    ?: continue

            if (
                !isSameChannel(
                    uploader,
                    allowedChannel
                )
            ) {
                continue
            }

            val url =
                item.url
                    ?: continue

            if (
                url.isBlank()
            ) {
                continue
            }

            candidates.add(
                item
            )
        }

        if (
            candidates.isEmpty()
        ) {
            return null
        }

        // Keep this runtime-compatible with CloudStream builds whose bundled
        // NewPipeExtractor does not expose DateWrapper.getInstant().
        // Search ordering supplies the available live candidate; no DateWrapper
        // method is invoked here.
        return candidates.firstOrNull()
    }

    /*
     * --------------------------------------------------
     * RELIGION
     * --------------------------------------------------
     *
     * FINAL ORDER:
     *
     * 1. Bengali dubbed religious serials
     * 2. Hindi versions of those serials
     * 3. Other Hindi religious/mythological serials
     *
     * Bengali and Hindi are deduplicated separately.
     */

    private enum class ReligionLanguage {
        BENGALI,
        HINDI
    }

    private data class ReligionPlaylistCandidate(
        val title: String,
        val url: String,
        val thumbnail: String?,
        val uploader: String,
        val language: ReligionLanguage,
        val seriesKey: String,
        val score: Int
    )

    private fun religionCandidateToSearchResponse(
        candidate: ReligionPlaylistCandidate
    ): SearchResponse {

        return newMovieSearchResponse(
            candidate.title,
            candidate.url,
            TvType.TvSeries
        ) {

            posterUrl =
                candidate.thumbnail
        }
    }


    private data class ReligionSearchTask(
        val query: String,
        val show: BengaliDubbedShow?,
        val language: ReligionLanguage
    )

    private fun religionSearchTasks(): List<ReligionSearchTask> {
        val tasks = mutableListOf<ReligionSearchTask>()

        for (show in bengaliDubbedShows) {
            show.bengaliNames.take(3).forEach { title ->
                tasks.add(ReligionSearchTask("$title playlist", show, ReligionLanguage.BENGALI))
                tasks.add(ReligionSearchTask("$title full episodes playlist", show, ReligionLanguage.BENGALI))
            }
            show.hindiNames.take(2).forEach { title ->
                tasks.add(ReligionSearchTask("$title playlist", show, ReligionLanguage.HINDI))
                tasks.add(ReligionSearchTask("$title full episodes playlist", show, ReligionLanguage.HINDI))
            }
        }

        for (query in additionalHindiReligionShows) {
            tasks.add(ReligionSearchTask("$query playlist", null, ReligionLanguage.HINDI))
            tasks.add(ReligionSearchTask("$query full episodes playlist", null, ReligionLanguage.HINDI))
        }

        return tasks.distinctBy { it.query }
    }

    private suspend fun appendReligionBatch() {
        val tasks = religionSearchTasks()
        if (tasks.isEmpty()) {
            exhaustedSearchSections.add("religion")
            return
        }

        val start = Math.floorMod(
            religionContinuationOffset.getAndAdd(RELIGION_BACKGROUND_QUERY_BATCH_SIZE),
            tasks.size
        )

        val selected = (0 until tasks.size)
            .map { offset -> tasks[(start + offset) % tasks.size] }
            .filterNot { task -> "religion|${task.query}" in exhaustedSearchQueries }
            .take(RELIGION_BACKGROUND_QUERY_BATCH_SIZE)

        if (selected.isEmpty()) {
            updateSearchSectionExhaustion("religion", tasks.map { it.query })
            return
        }

        val nextQueryResults = coroutineScope {
            selected.map { task ->
                async(Dispatchers.IO) {
                    task to fetchNextSearchItemsBatch("religion", listOf(task.query), 1)
                }
            }.awaitAll()
        }

        val current = cachedResponses("religion", "religion", MAX_CACHED_ITEMS)
        val seenUrls = current.mapNotNull { it.url }.toMutableSet()
        val newCandidates = mutableListOf<ReligionPlaylistCandidate>()

        for ((task, items) in nextQueryResults) {
            for (item in items) {
                if (item !is PlaylistInfoItem) continue

                val title = item.name?.trim().orEmpty()
                val url = item.url?.trim().orEmpty()
                val uploader = item.uploaderName?.trim().orEmpty()

                if (title.isBlank() || url.isBlank()) continue
                if (!url.contains("playlist?list=", ignoreCase = true)) continue
                if (url in seenUrls) continue

                val candidate = when {
                    task.show != null && task.language == ReligionLanguage.BENGALI -> {
                        val show = task.show
                        if (!isValidBengaliDubbedPlaylist(title, uploader, show)) continue
                        ReligionPlaylistCandidate(
                            title, url, item.thumbnails.lastOrNull()?.url, uploader,
                            ReligionLanguage.BENGALI, show.key,
                            calculateBengaliPlaylistScore(title, uploader, show)
                        )
                    }

                    task.show != null && task.language == ReligionLanguage.HINDI -> {
                        val show = task.show
                        if (!isValidHindiPlaylist(title, uploader, show)) continue
                        ReligionPlaylistCandidate(
                            title, url, item.thumbnails.lastOrNull()?.url, uploader,
                            ReligionLanguage.HINDI, show.key,
                            calculateHindiPlaylistScore(title, uploader, show)
                        )
                    }

                    else -> {
                        if (!isValidGeneralHindiReligionPlaylist(title, uploader)) continue
                        val seriesKey = detectReligionSeriesKey("$title $uploader") ?: continue
                        ReligionPlaylistCandidate(
                            title, url, item.thumbnails.lastOrNull()?.url, uploader,
                            ReligionLanguage.HINDI, seriesKey,
                            calculateGeneralHindiScore(title, uploader)
                        )
                    }
                }

                if (seenUrls.add(candidate.url)) newCandidates.add(candidate)
            }
        }

        updateSearchSectionExhaustion("religion", tasks.map { it.query })
        if (newCandidates.isEmpty()) return

        val newResults = newCandidates
            .sortedWith(
                compareBy<ReligionPlaylistCandidate> { it.language.ordinal }
                    .thenByDescending { it.score }
                    .thenBy { it.title.lowercase() }
            )
            .map { religionCandidateToSearchResponse(it) }

        putCachedResponses(
            "religion",
            (current + newResults).distinctBy { it.url },
            30 * 60 * 1000L
        )
    }

    private suspend fun getReligionPage(page: Int): HomePageResponse {
        if (page > 1) {
            return getCachedHomePageChunk(
                "religion",
                "Religion",
                page
            )
        }

        val cached = cachedResponses("religion", "religion")
        if (cached.isNotEmpty()) {
            scheduleBackgroundRefresh("religion") {
                buildReligionPageFull(1, fastMode = false, forceRefresh = true)
            }
            return newHomePageResponse(
                listOf(HomePageList("Religion", cached.take(FAST_VISIBLE_COUNT), true)),
                true
            )
        }

        val fast = getReligionFastPage()
        scheduleBackgroundRefresh("religion") {
            buildReligionPageFull(1, fastMode = false, forceRefresh = true)
        }
        return fast
    }

    private suspend fun getReligionFastPage(): HomePageResponse {
        val results = mutableListOf<SearchResponse>()
        val seenKeys = mutableSetOf<String>()

        suspend fun findFastBengali(show: BengaliDubbedShow): ReligionPlaylistCandidate? {
            val queries = show.bengaliNames.take(1).map { "$it playlist" }
            val items = fetchSearchItemsInBatches(queries, 1, fastMode = true).flatten()

            return items.asSequence()
                .filterIsInstance<PlaylistInfoItem>()
                .mapNotNull { item ->
                    val title = item.name?.trim().orEmpty()
                    val url = item.url?.trim().orEmpty()
                    val uploader = item.uploaderName?.trim().orEmpty()
                    if (title.isBlank() || url.isBlank() || !url.contains("playlist?list=", true)) null
                    else if (!isValidBengaliDubbedPlaylist(title, uploader, show)) null
                    else ReligionPlaylistCandidate(
                        title,
                        url,
                        item.thumbnails.lastOrNull()?.url,
                        uploader,
                        ReligionLanguage.BENGALI,
                        show.key,
                        calculateBengaliPlaylistScore(title, uploader, show)
                    )
                }
                .maxByOrNull { it.score }
        }

        suspend fun findFastHindi(show: BengaliDubbedShow): ReligionPlaylistCandidate? {
            val queries = show.hindiNames.take(1).map { "$it playlist" }
            val items = fetchSearchItemsInBatches(queries, 1, fastMode = true).flatten()

            return items.asSequence()
                .filterIsInstance<PlaylistInfoItem>()
                .mapNotNull { item ->
                    val title = item.name?.trim().orEmpty()
                    val url = item.url?.trim().orEmpty()
                    val uploader = item.uploaderName?.trim().orEmpty()
                    if (title.isBlank() || url.isBlank() || !url.contains("playlist?list=", true)) null
                    else if (!isValidHindiPlaylist(title, uploader, show)) null
                    else ReligionPlaylistCandidate(
                        title,
                        url,
                        item.thumbnails.lastOrNull()?.url,
                        uploader,
                        ReligionLanguage.HINDI,
                        show.key,
                        calculateHindiPlaylistScore(title, uploader, show)
                    )
                }
                .maxByOrNull { it.score }
        }

        val bengali =
            withTimeoutOrNull(2_400L) {
                coroutineScope {
                    bengaliDubbedShows
                        .take(3)
                        .map { show -> async { findFastBengali(show) } }
                        .awaitAll()
                        .filterNotNull()
                }
            } ?: emptyList()

        val hindi =
            withTimeoutOrNull(2_400L) {
                coroutineScope {
                    bengaliDubbedShows
                        .take(3)
                        .map { show -> async { findFastHindi(show) } }
                        .awaitAll()
                        .filterNotNull()
                }
            } ?: emptyList()

        (bengali + hindi).forEach { candidate ->
            if (!seenKeys.add(candidate.seriesKey)) {
                // Keep Bengali and Hindi entries separately in the cache/UI.
                // Use the full URL as the uniqueness key when language differs.
                if (candidate.language == ReligionLanguage.BENGALI) return@forEach
            }

            results.add(religionCandidateToSearchResponse(candidate))
        }

        return newHomePageResponse(
            listOf(HomePageList("Religion", results.take(FAST_VISIBLE_COUNT), true)),
            true
        )
    }

    private suspend fun buildReligionPageFull(
        page: Int,
        fastMode: Boolean = false,
        forceRefresh: Boolean = false
    ): HomePageResponse {

        if (page > 1) {

            return newHomePageResponse(
                emptyList(),
                false
            )
        }

        if (!fastMode && !forceRefresh) {
            getCachedHomePage(
                religionHomeCache,
                "religion"
            )?.let {
                return it
            }
        }

        val bengaliResults =
            mutableListOf<ReligionPlaylistCandidate>()

        val hindiResults =
            mutableListOf<ReligionPlaylistCandidate>()

        /*
         * Bengali first.
         */

        for (
            batch in bengaliDubbedShows.chunked(
                4
            )
        ) {

            val found =
                coroutineScope {

                    batch.map { show ->

                        async {

                            findBestBengaliPlaylist(
                                show
                            )
                        }

                    }.awaitAll()
                }

            found
                .filterNotNull()
                .forEach {
                    bengaliResults.add(
                        it
                    )
                }
        }

        /*
         * Hindi versions of the same shows.
         */

        for (
            batch in bengaliDubbedShows.chunked(
                4
            )
        ) {

            val found =
                coroutineScope {

                    batch.map { show ->

                        async {

                            findBestHindiPlaylist(
                                show
                            )
                        }

                    }.awaitAll()
                }

            found
                .filterNotNull()
                .forEach {
                    hindiResults.add(
                        it
                    )
                }
        }

        /*
         * Additional Hindi shows.
         */

        val existingHindiKeys =
            hindiResults
                .map {
                    it.seriesKey
                }
                .toMutableSet()

        for (
            batch in additionalHindiReligionShows.chunked(
                6
            )
        ) {

            val found =
                coroutineScope {

                    batch.map { query ->

                        async {

                            findBestAdditionalHindiPlaylist(
                                query
                            )
                        }

                    }.awaitAll()
                }

            for (
                candidate in found.filterNotNull()
            ) {

                if (
                    !existingHindiKeys.add(
                        candidate.seriesKey
                    )
                ) {
                    continue
                }

                hindiResults.add(
                    candidate
                )
            }
        }

        updateSearchSectionExhaustion(
            "religion",
            religionSearchTasks().map { it.query }
        )

        val finalResults =
            mutableListOf<SearchResponse>()

        /*
         * Bengali first.
         */

        finalResults.addAll(
            bengaliResults
                .distinctBy {
                    it.seriesKey
                }
                .map {
                    religionCandidateToSearchResponse(
                        it
                    )
                }
        )

        /*
         * Hindi second.
         */

        finalResults.addAll(
            hindiResults
                .distinctBy {
                    it.seriesKey
                }
                .map {
                    religionCandidateToSearchResponse(
                        it
                    )
                }
        )

        val response =
            newHomePageResponse(
                listOf(
                    HomePageList(
                        "Religion",
                        finalResults.take(FAST_VISIBLE_COUNT),
                        true
                    )
                ),
                true
            )

        putCachedHomePage(
            religionHomeCache,
            "religion",
            response,
            30 * 60 * 1000L
        )

        putCachedResponses("religion", finalResults, 30 * 60 * 1000L)

        return response
    }

    /*
     * --------------------------------------------------
     * BEST BENGALI PLAYLIST
     * --------------------------------------------------
     */

    private suspend fun findBestBengaliPlaylist(
        show: BengaliDubbedShow
    ): ReligionPlaylistCandidate? {

        val queries =
            show.bengaliNames
                .take(3)
                .flatMap {
                    listOf(
                        "$it playlist",
                        "$it full episodes playlist"
                    )
                }

        val candidates =
            mutableListOf<ReligionPlaylistCandidate>()

        val seenUrls =
            mutableSetOf<String>()

        for (
            items in fetchSearchItemsInBatches(
                queries,
                4,
                continuationSection = "religion"
            )
        ) {

            for (item in items) {

                if (
                    item !is PlaylistInfoItem
                ) {
                    continue
                }

                val url =
                    item.url
                        ?.trim()
                        ?: continue

                if (
                    url.isBlank() ||
                    !url.contains(
                        "playlist?list=",
                        ignoreCase = true
                    )
                ) {
                    continue
                }

                if (
                    !seenUrls.add(
                        url
                    )
                ) {
                    continue
                }

                val title =
                    item.name
                        ?.trim()
                        ?: continue

                if (
                    title.isBlank()
                ) {
                    continue
                }

                val uploader =
                    item.uploaderName
                        ?.trim()
                        ?: ""

                if (
                    !isValidBengaliDubbedPlaylist(
                        title,
                        uploader,
                        show
                    )
                ) {
                    continue
                }

                candidates.add(
                    ReligionPlaylistCandidate(
                        title = title,
                        url = url,
                        thumbnail =
                            item.thumbnails
                                .lastOrNull()
                                ?.url,
                        uploader = uploader,
                        language =
                            ReligionLanguage.BENGALI,
                        seriesKey =
                            show.key,
                        score =
                            calculateBengaliPlaylistScore(
                                title,
                                uploader,
                                show
                            )
                    )
                )
            }
        }

        return candidates.maxWithOrNull(
            compareBy<ReligionPlaylistCandidate> {
                it.score
            }.thenByDescending {
                it.title.length
            }
        )
    }

    /*
     * --------------------------------------------------
     * BEST HINDI PLAYLIST
     * --------------------------------------------------
     */

    private suspend fun findBestHindiPlaylist(
        show: BengaliDubbedShow
    ): ReligionPlaylistCandidate? {

        val queries =
            show.hindiNames
                .take(2)
                .flatMap {
                    listOf(
                        "$it playlist",
                        "$it full episodes playlist"
                    )
                }

        val candidates =
            mutableListOf<ReligionPlaylistCandidate>()

        val seenUrls =
            mutableSetOf<String>()

        for (
            items in fetchSearchItemsInBatches(
                queries,
                4,
                continuationSection = "religion"
            )
        ) {

            for (item in items) {

                if (
                    item !is PlaylistInfoItem
                ) {
                    continue
                }

                val url =
                    item.url
                        ?.trim()
                        ?: continue

                if (
                    url.isBlank() ||
                    !url.contains(
                        "playlist?list=",
                        ignoreCase = true
                    )
                ) {
                    continue
                }

                if (
                    !seenUrls.add(
                        url
                    )
                ) {
                    continue
                }

                val title =
                    item.name
                        ?.trim()
                        ?: continue

                if (
                    title.isBlank()
                ) {
                    continue
                }

                val uploader =
                    item.uploaderName
                        ?.trim()
                        ?: ""

                if (
                    !isValidHindiPlaylist(
                        title,
                        uploader,
                        show
                    )
                ) {
                    continue
                }

                candidates.add(
                    ReligionPlaylistCandidate(
                        title = title,
                        url = url,
                        thumbnail =
                            item.thumbnails
                                .lastOrNull()
                                ?.url,
                        uploader = uploader,
                        language =
                            ReligionLanguage.HINDI,
                        seriesKey =
                            show.key,
                        score =
                            calculateHindiPlaylistScore(
                                title,
                                uploader,
                                show
                            )
                    )
                )
            }
        }

        return candidates.maxWithOrNull(
            compareBy<ReligionPlaylistCandidate> {
                it.score
            }.thenByDescending {
                it.title.length
            }
        )
    }

    /*
     * --------------------------------------------------
     * ADDITIONAL HINDI PLAYLIST
     * --------------------------------------------------
     */

    private suspend fun findBestAdditionalHindiPlaylist(
        query: String
    ): ReligionPlaylistCandidate? {

        val items =
            fetchSearchItemsInBatches(
                listOf(
                    "$query playlist",
                    "$query full episodes playlist"
                ),
                2,
                continuationSection = "religion"
            ).flatten()

        val candidates =
            mutableListOf<ReligionPlaylistCandidate>()

        val seenUrls =
            mutableSetOf<String>()

        for (item in items) {

            if (
                item !is PlaylistInfoItem
            ) {
                continue
            }

            val url =
                item.url
                    ?.trim()
                    ?: continue

            if (
                url.isBlank() ||
                !url.contains(
                    "playlist?list=",
                    ignoreCase = true
                )
            ) {
                continue
            }

            if (
                !seenUrls.add(
                    url
                )
            ) {
                continue
            }

            val title =
                item.name
                    ?.trim()
                    ?: continue

            if (
                title.isBlank()
            ) {
                continue
            }

            val uploader =
                item.uploaderName
                    ?.trim()
                    ?: ""

            if (
                !isValidGeneralHindiReligionPlaylist(
                    title,
                    uploader
                )
            ) {
                continue
            }

            val seriesKey =
                detectReligionSeriesKey(
                    "$query $title"
                ) ?: continue

            candidates.add(
                ReligionPlaylistCandidate(
                    title = title,
                    url = url,
                    thumbnail =
                        item.thumbnails
                            .lastOrNull()
                            ?.url,
                    uploader = uploader,
                    language =
                        ReligionLanguage.HINDI,
                    seriesKey =
                        seriesKey,
                    score =
                        calculateGeneralHindiScore(
                            title,
                            uploader
                        )
                )
            )
        }

        return candidates.maxWithOrNull(
            compareBy<ReligionPlaylistCandidate> {
                it.score
            }.thenByDescending {
                it.title.length
            }
        )
    }

    /*
     * --------------------------------------------------
     * BENGALI VALIDATION
     * --------------------------------------------------
     */

    private fun isValidBengaliDubbedPlaylist(
        title: String,
        uploader: String,
        show: BengaliDubbedShow
    ): Boolean {

        val combined =
            "$title $uploader"
                .lowercase()

        if (
            containsAny(
                combined,
                religionExcludeKeywords
            )
        ) {
            return false
        }

        if (
            containsAny(
                combined,
                religionBangladeshKeywords
            )
        ) {
            return false
        }

        val matchesShow =
            show.bengaliNames.any {
                combined.contains(
                    it.lowercase()
                )
            }

        val officialChannel =
            show.officialChannels.any {
                combined.contains(
                    it.lowercase()
                )
            }

        if (
            !matchesShow &&
            !officialChannel
        ) {
            return false
        }

        return true
    }

    /*
     * --------------------------------------------------
     * HINDI VALIDATION
     * --------------------------------------------------
     */

    private fun isValidHindiPlaylist(
        title: String,
        uploader: String,
        show: BengaliDubbedShow
    ): Boolean {

        val combined =
            "$title $uploader"
                .lowercase()

        if (
            containsAny(
                combined,
                religionExcludeKeywords
            )
        ) {
            return false
        }

        if (
            containsAny(
                combined,
                religionBangladeshKeywords
            )
        ) {
            return false
        }

        val matchesShow =
            show.hindiNames.any {
                combined.contains(
                    it.lowercase()
                )
            }

        val officialChannel =
            show.officialChannels.any {
                combined.contains(
                    it.lowercase()
                )
            }

        if (
            !matchesShow &&
            !officialChannel
        ) {
            return false
        }

        return true
    }

    /*
     * --------------------------------------------------
     * GENERAL HINDI RELIGION VALIDATION
     * --------------------------------------------------
     */

    private fun isValidGeneralHindiReligionPlaylist(
        title: String,
        uploader: String
    ): Boolean {

        val combined =
            "$title $uploader"
                .lowercase()

        if (
            containsAny(
                combined,
                religionExcludeKeywords
            )
        ) {
            return false
        }

        if (
            containsAny(
                combined,
                religionBangladeshKeywords
            )
        ) {
            return false
        }

        val hasHindiSignal =
            combined.contains(
                "hindi"
            ) ||
                combined.contains(
                    "india"
                ) ||
                combined.contains(
                    "serial"
                ) ||
                combined.contains(
                    "episodes"
                ) ||
                combined.contains(
                    "star plus"
                ) ||
                combined.contains(
                    "colors"
                ) ||
                combined.contains(
                    "sony"
                ) ||
                combined.contains(
                    "life ok"
                )

        if (
            !hasHindiSignal
        ) {
            return false
        }

        return detectReligionSeriesKey(
            combined
        ) != null
    }

    /*
     * --------------------------------------------------
     * BENGALI SCORE
     * --------------------------------------------------
     */

    private fun calculateBengaliPlaylistScore(
        title: String,
        uploader: String,
        show: BengaliDubbedShow
    ): Int {

        val combined =
            "$title $uploader"
                .lowercase()

        var score = 100

        if (
            combined.contains(
                "bangla"
            )
        ) {
            score += 35
        }

        if (
            combined.contains(
                "bengali"
            )
        ) {
            score += 35
        }

        if (
            combined.contains(
                "বাংলা"
            )
        ) {
            score += 40
        }

        if (
            combined.contains(
                "dub"
            )
        ) {
            score += 20
        }

        if (
            combined.contains(
                "ডাব"
            )
        ) {
            score += 20
        }

        if (
            combined.contains(
                "full episodes"
            )
        ) {
            score += 25
        }

        if (
            combined.contains(
                "complete episodes"
            )
        ) {
            score += 25
        }

        if (
            combined.contains(
                "all episodes"
            )
        ) {
            score += 20
        }

        if (
            combined.contains(
                "সম্পূর্ণ"
            )
        ) {
            score += 20
        }

        for (
            channel in show.officialChannels
        ) {

            if (
                combined.contains(
                    channel.lowercase()
                )
            ) {
                score += 80
            }
        }

        if (
            combined.contains(
                "official"
            )
        ) {
            score += 100
        }

        if (
            combined.contains(
                "my playlist"
            )
        ) {
            score -= 100
        }

        if (
            combined.contains(
                "fan made"
            )
        ) {
            score -= 100
        }

        if (
            combined.contains(
                "fanmade"
            )
        ) {
            score -= 100
        }

        if (
            combined.contains(
                "collection"
            )
        ) {
            score -= 60
        }

        if (
            combined.contains(
                "saved"
            )
        ) {
            score -= 60
        }

        if (
            combined.contains(
                "backup"
            )
        ) {
            score -= 60
        }

        if (
            combined.contains(
                "reupload"
            )
        ) {
            score -= 80
        }

        if (
            combined.contains(
                "archive"
            )
        ) {
            score -= 50
        }

        return score
    }

    /*
     * --------------------------------------------------
     * HINDI SCORE
     * --------------------------------------------------
     */

    private fun calculateHindiPlaylistScore(
        title: String,
        uploader: String,
        show: BengaliDubbedShow
    ): Int {

        val combined =
            "$title $uploader"
                .lowercase()

        var score = 100

        if (
            combined.contains(
                "hindi"
            )
        ) {
            score += 25
        }

        if (
            combined.contains(
                "full episodes"
            )
        ) {
            score += 25
        }

        if (
            combined.contains(
                "complete episodes"
            )
        ) {
            score += 25
        }

        if (
            combined.contains(
                "all episodes"
            )
        ) {
            score += 20
        }

        for (
            channel in show.officialChannels
        ) {

            if (
                combined.contains(
                    channel.lowercase()
                )
            ) {
                score += 80
            }
        }

        if (
            combined.contains(
                "official"
            )
        ) {
            score += 100
        }

        if (
            combined.contains(
                "my playlist"
            )
        ) {
            score -= 100
        }

        if (
            combined.contains(
                "fan made"
            )
        ) {
            score -= 100
        }

        if (
            combined.contains(
                "fanmade"
            )
        ) {
            score -= 100
        }

        if (
            combined.contains(
                "collection"
            )
        ) {
            score -= 60
        }

        if (
            combined.contains(
                "saved"
            )
        ) {
            score -= 60
        }

        if (
            combined.contains(
                "backup"
            )
        ) {
            score -= 60
        }

        if (
            combined.contains(
                "reupload"
            )
        ) {
            score -= 80
        }

        return score
    }

    /*
     * --------------------------------------------------
     * GENERAL HINDI SCORE
     * --------------------------------------------------
     */

    private fun calculateGeneralHindiScore(
        title: String,
        uploader: String
    ): Int {

        val combined =
            "$title $uploader"
                .lowercase()

        var score = 100

        if (
            combined.contains(
                "official"
            )
        ) {
            score += 100
        }

        if (
            combined.contains(
                "full episodes"
            )
        ) {
            score += 30
        }

        if (
            combined.contains(
                "complete episodes"
            )
        ) {
            score += 30
        }

        if (
            combined.contains(
                "all episodes"
            )
        ) {
            score += 20
        }

        if (
            combined.contains(
                "star plus"
            )
        ) {
            score += 70
        }

        if (
            combined.contains(
                "colors"
            )
        ) {
            score += 70
        }

        if (
            combined.contains(
                "sony"
            )
        ) {
            score += 70
        }

        if (
            combined.contains(
                "life ok"
            )
        ) {
            score += 60
        }

        if (
            combined.contains(
                "star bharat"
            )
        ) {
            score += 70
        }

        if (
            combined.contains(
                "fan"
            )
        ) {
            score -= 80
        }

        if (
            combined.contains(
                "collection"
            )
        ) {
            score -= 60
        }

        if (
            combined.contains(
                "reupload"
            )
        ) {
            score -= 80
        }

        return score
    }

    /*
     * --------------------------------------------------
     * DETECT RELIGION SERIES KEY
     * --------------------------------------------------
     */

    private fun detectReligionSeriesKey(
        text: String
    ): String? {

        val normalized =
            normalizeReligionText(
                text
            )

        val ordered =
            religionSeriesAliases.entries
                .sortedByDescending {
                    it.value.maxOfOrNull {
                        alias ->
                        alias.length
                    } ?: 0
                }

        for (
            (key, aliases)
            in ordered
        ) {

            for (
                alias in aliases
            ) {

                val normalizedAlias =
                    normalizeReligionText(
                        alias
                    )

                if (
                    normalized.contains(
                        normalizedAlias
                    )
                ) {
                    return key
                }
            }
        }

        return null
    }

    /*
     * --------------------------------------------------
     * NORMALIZE RELIGION TEXT
     * --------------------------------------------------
     */

    private fun normalizeReligionText(
        value: String
    ): String {

        return value
            .lowercase()
            .replace(
                Regex(
                    "[^\\p{L}\\p{N}]+"
                ),
                ""
            )
    }

    /*
     * --------------------------------------------------
     * STRING HELPERS
     * --------------------------------------------------
     */

    private fun containsAny(
        text: String,
        keywords: List<String>
    ): Boolean {

        val lower =
            text.lowercase()

        return keywords.any {
            lower.contains(
                it.lowercase()
            )
        }
    }

    /*
     * --------------------------------------------------
     * CHANNEL COMPARISON
     * --------------------------------------------------
     */

    private fun isSameChannel(
        first: String,
        second: String
    ): Boolean {

        return normalizeChannelName(
            first
        ) ==
            normalizeChannelName(
                second
            )
    }

    private fun normalizeChannelName(
        value: String
    ): String {

        return value
            .lowercase()
            .replace(
                Regex(
                    "[^a-z0-9]+"
                ),
                ""
            )
    }

    /*
     * --------------------------------------------------
     * NORMAL SEARCH
     * --------------------------------------------------
     */

    private suspend fun buildGenericKioskFast(
        kioskId: String,
        sectionName: String,
        cacheSection: String
    ): HomePageResponse {
        val pageData =
            try {
                val extractor = getKioskExtractor(kioskId)

                withTimeoutOrNull(1_650L) {
                    extractor.fetchPage()
                    extractor.initialPage
                }
            } catch (_: Exception) {
                null
            }

        if (pageData != null) {
            pageCache[kioskId] = pageData.nextPage

            if (pageData.nextPage != null) {
                genericContinuationCache[kioskId] = pageData.nextPage
            } else {
                genericContinuationCache.remove(kioskId)
            }
        }

        val results =
            pageData
                ?.items
                ?.map { it.toSearchResponse() }
                ?.take(FAST_VISIBLE_COUNT)
                ?: emptyList()

        if (results.isNotEmpty()) {
            putCachedResponses(cacheSection, results, 15 * 60 * 1000L)
        }

        return newHomePageResponse(
            listOf(
                HomePageList(
                    sectionName,
                    results.take(FAST_VISIBLE_COUNT),
                    true
                )
            ),
            true
        )
    }

    private suspend fun refreshGenericKioskHome(
        kioskId: String,
        sectionName: String,
        cacheSection: String
    ) {
        val fresh =
            try {
                withTimeoutOrNull(8_000L) {
                    val extractor =
                        getKioskExtractor(kioskId)

                    extractor.fetchPage()

                    val collected =
                        mutableListOf<SearchResponse>()

                    var page =
                        extractor.initialPage

                    repeat(
                        GENERIC_BACKGROUND_PAGES
                    ) {
                        collected.addAll(
                            page.items.map {
                                it.toSearchResponse()
                            }
                        )

                        if (
                            collected.size >=
                            HOME_CACHE_LIMIT ||
                            !page.hasNextPage()
                        ) {
                            return@repeat
                        }

                        page =
                            extractor.getPage(
                                page.nextPage
                            )
                    }

                    if (page.nextPage != null) {
                        genericContinuationCache[
                            kioskId
                        ] = page.nextPage
                    } else {
                        genericContinuationCache.remove(kioskId)
                    }

                    collected
                        .distinctBy {
                            it.url
                        }
                        .take(
                            HOME_CACHE_LIMIT
                        )
                } ?: emptyList()
            } catch (_: Exception) {
                emptyList()
            }

        if (fresh.isEmpty()) return

        putCachedResponses(
            cacheSection,
            fresh,
            15 * 60 * 1000L
        )
    }

    override suspend fun search(
        query: String,
        page: Int
    ): SearchResponseList {

        val cleanQuery =
            query.trim()

        if (
            cleanQuery.isBlank()
        ) {

            return newSearchResponseList(
                emptyList(),
                false
            )
        }

        val cacheKey =
            cleanQuery.lowercase()

        val extractor =
            service.getSearchExtractor(
                cleanQuery
            )

        val pageData =
            try {

                if (
                    page == 1 ||
                    !searchPageCache.containsKey(
                        cacheKey
                    )
                ) {

                    extractor.fetchPage()

                    extractor
                        .initialPage
                        .also {

                            searchPageCache[
                                cacheKey
                            ] =
                                it.nextPage
                        }

                } else {

                    val next =
                        searchPageCache[
                            cacheKey
                        ] ?: return newSearchResponseList(
                            emptyList(),
                            false
                        )

                    extractor
                        .getPage(
                            next
                        )
                        .also {

                            searchPageCache[
                                cacheKey
                            ] =
                                it.nextPage
                        }
                }

            } catch (
                _: Exception
            ) {

                return newSearchResponseList(
                    emptyList(),
                    false
                )
            }

        val results =
            pageData.items.map {
                it.toSearchResponse()
            }

        return newSearchResponseList(
            results,
            pageData.hasNextPage()
        )
    }

    /*
     * --------------------------------------------------
     * QUICK SEARCH
     * --------------------------------------------------
     */

    override suspend fun quickSearch(
        query: String
    ): List<SearchResponse> {

        return search(
            query,
            1
        ).items
    }

    /*
     * --------------------------------------------------
     * KIOSK
     * --------------------------------------------------
     */

    private fun getKioskExtractor(
        kioskId: String?
    ): KioskExtractor<out InfoItem> {

        return if (
            kioskId.isNullOrBlank()
        ) {

            service.kioskList
                .getDefaultKioskExtractor(
                    null
                )

        } else {

            service.kioskList
                .getExtractorById(
                    kioskId,
                    null
                )
        }
    }

    /*
     * --------------------------------------------------
     * INFO ITEM
     * --------------------------------------------------
     */

    private fun InfoItem.toSearchResponse():
        SearchResponse {

        val itemName =
            name ?: "Unknown"

        val itemUrl =
            url ?: ""

        return newMovieSearchResponse(
            itemName,
            itemUrl,
            TvType.Others
        ) {

            posterUrl =
                thumbnails
                    .lastOrNull()
                    ?.url
        }
    }

    /*
     * --------------------------------------------------
     * LOAD
     * --------------------------------------------------
     */

    override suspend fun load(
        url: String
    ): LoadResponse {

        if (url.contains(ANIME_SERIES_URL_PREFIX)) {
            return loadGroupedAnimeSeries(url)
        }

        return when (
            getUrlType(
                url
            )
        ) {

            UrlType.Video ->
                loadVideo(
                    url
                )

            UrlType.Channel ->
                loadChannel(
                    url
                )

            UrlType.Playlist ->
                loadPlaylist(
                    url
                )

            UrlType.Unknown ->
                throw RuntimeException(
                    "Unsupported YouTube URL"
                )
        }
    }

    private enum class UrlType {
        Video,
        Channel,
        Playlist,
        Unknown
    }

    private fun getUrlType(
        url: String
    ): UrlType {

        val cleanUrl =
            url.lowercase()

        return when {

            cleanUrl.contains(
                "/watch?v="
            ) ->
                UrlType.Video

            cleanUrl.contains(
                "youtu.be/"
            ) ->
                UrlType.Video

            cleanUrl.contains(
                "/shorts/"
            ) ->
                UrlType.Video

            cleanUrl.contains(
                "/channel/"
            ) ->
                UrlType.Channel

            cleanUrl.contains(
                "/@"
            ) ->
                UrlType.Channel

            cleanUrl.contains(
                "/c/"
            ) ->
                UrlType.Channel

            cleanUrl.contains(
                "/user/"
            ) ->
                UrlType.Channel

            cleanUrl.contains(
                "/playlist?list="
            ) ->
                UrlType.Playlist

            else ->
                UrlType.Unknown
        }
    }

    /*
     * --------------------------------------------------
     * VIDEO
     * --------------------------------------------------
     */

    private suspend fun loadVideo(
        url: String
    ): LoadResponse {
        val extractor = service.getStreamExtractor(url)
        extractor.fetchPage()

        val title = runCatching { extractor.name }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "YouTube Video"

        val isLive = runCatching {
            extractor.streamType.name.contains("LIVE", ignoreCase = true)
        }.getOrDefault(false)

        val description = runCatching {
            extractor.description.content.toString()
        }.getOrDefault("")

        val poster = runCatching {
            extractor.thumbnails.lastOrNull()?.url
        }.getOrNull()

        val durationSeconds = runCatching {
            extractor.length
        }.getOrDefault(0L)

        val uploader = runCatching {
            extractor.uploaderName
        }.getOrDefault("")

        val uploaderAvatar = runCatching {
            extractor.uploaderAvatars.lastOrNull()?.url
        }.getOrNull().orEmpty()

        val tags = runCatching {
            extractor.tags.take(5).toList()
        }.getOrNull()

        return newMovieLoadResponse(
            title,
            url,
            if (isLive) TvType.Live else TvType.Others,
            url
        ) {
            plot = description
            posterUrl = poster

            if (durationSeconds > 0L) {
                duration = durationSeconds
                    .coerceAtMost(Int.MAX_VALUE.toLong())
                    .toInt()
            }

            if (uploader.isNotBlank()) {
                actors = listOf(
                    ActorData(
                        Actor(uploader, uploaderAvatar)
                    )
                )
            }

            this.tags = tags
        }
    }

    /*
     * --------------------------------------------------
     * CHANNEL
     * --------------------------------------------------
     */

    private suspend fun loadChannel(
        url: String
    ): LoadResponse {

        val extractor =
            service.getChannelExtractor(
                url
            )

        extractor.fetchPage()

        val channelName =
            extractor.name

        val channelDescription =
            extractor.description

        val channelAvatar =
            extractor.avatars
                .lastOrNull()
                ?.url

        val channelBanner =
            extractor.banners
                .lastOrNull()
                ?.url

        val tabs =
            extractor.tabs

        val videosTab =
            tabs.firstOrNull {
                it.url.contains(
                    "/videos"
                )
            }
                ?: tabs.firstOrNull()
                ?: throw RuntimeException(
                    "No videos tab found"
                )

        val videosExtractor =
            service.getChannelTabExtractor(
                videosTab
            )

        val episodes =
            mutableListOf<Episode>()

        var page =
            videosExtractor.initialPage

        episodes.addAll(
            page.items.map { item ->

                newEpisode(
                    item.url
                ) {

                    name =
                        item.name

                    posterUrl =
                        item.thumbnails
                            .lastOrNull()
                            ?.url
                }
            }
        )

        var pagesLoaded =
            1

        val maxPages =
            5

        while (
            page.hasNextPage() &&
            pagesLoaded < maxPages
        ) {

            page =
                videosExtractor.getPage(
                    page.nextPage
                )

            episodes.addAll(
                page.items.map { item ->

                    newEpisode(
                        item.url
                    ) {

                        name =
                            item.name

                        posterUrl =
                            item.thumbnails
                                .lastOrNull()
                                ?.url
                    }
                }
            )

            pagesLoaded++
        }

        return newTvSeriesLoadResponse(
            channelName,
            url,
            TvType.TvSeries,
            episodes
        ) {

            plot =
                channelDescription

            posterUrl =
                channelBanner

            backgroundPosterUrl =
                channelBanner

            tags =
                listOf(
                    "Channel"
                )

            actors =
                listOf(
                    ActorData(
                        Actor(
                            channelName,
                            channelAvatar ?: ""
                        )
                    )
                )
        }
    }

    /*
     * --------------------------------------------------
     * PLAYLIST
     * --------------------------------------------------
     */

    private suspend fun loadPlaylist(
        url: String
    ): LoadResponse {
        val extractor = service.getPlaylistExtractor(url)
        extractor.fetchPage()

        val playlistName = extractor.name
        val playlistDescription = runCatching {
            extractor.description.content.toString()
        }.getOrDefault("")
        val playlistThumbnail = runCatching {
            extractor.thumbnails.lastOrNull()?.url
        }.getOrNull()
        val uploaderName = runCatching {
            extractor.uploaderName
        }.getOrDefault("")

        val episodes = mutableListOf<Episode>()
        val seenVideoIds = mutableSetOf<String>()

        fun appendPageItems(items: List<StreamInfoItem>): Int {
            var added = 0
            for (item in items) {
                val itemUrl = item.url?.trim().orEmpty()
                if (itemUrl.isBlank()) continue

                val normalizedUrl = canonicalYouTubeUrl(itemUrl)
                val key = videoIdFromUrl(normalizedUrl) ?: normalizedUrl
                if (!seenVideoIds.add(key)) continue

                val episodeName = item.name?.trim().orEmpty()
                val episodeNumber = episodes.size + 1
                episodes.add(
                    newEpisode(normalizedUrl) {
                        name = episodeName.ifBlank { "Episode $episodeNumber" }
                        episode = episodeNumber
                        posterUrl = item.thumbnails.lastOrNull()?.url
                    }
                )
                added++
            }
            return added
        }

        var page = extractor.getInitialPage()
        appendPageItems(page.items)

        // Continue until the extractor reports the end of the playlist.
        // If a continuation repeats or fails, keep valid episodes already collected.
        while (page.hasNextPage()) {
            val nextPage = runCatching {
                extractor.getPage(page.nextPage)
            }.getOrNull() ?: break

            val added = appendPageItems(nextPage.items)
            if (added == 0) break
            page = nextPage
        }

        return newTvSeriesLoadResponse(
            playlistName,
            url,
            TvType.TvSeries,
            episodes
        ) {
            plot = playlistDescription
            posterUrl = playlistThumbnail

            tags = if (uploaderName.isNotBlank()) {
                listOf("Channel: $uploaderName")
            } else {
                listOf("Playlist")
            }

            if (uploaderName.isNotBlank()) {
                val uploaderAvatar = runCatching {
                    extractor.uploaderAvatars.lastOrNull()?.url
                }.getOrNull().orEmpty()

                actors = listOf(
                    ActorData(
                        Actor(uploaderName, uploaderAvatar)
                    )
                )
            }
        }
    }

    private data class InnerTubeClient(
        val name: String,
        val version: String,
        val userAgent: String,
        val isEmbedded: Boolean = false
    )

    private data class InnerTubeVideoCandidate(
        val url: String,
        val height: Int,
        val bitrate: Int,
        val hasAudio: Boolean,
        val userAgent: String,
        val clientName: String
    )

    private data class InnerTubeAudioCandidate(
        val url: String,
        val bitrate: Int,
        val userAgent: String
    )

    private data class InnerTubeResult(
        val videoCandidates: List<InnerTubeVideoCandidate>,
        val audioCandidates: List<InnerTubeAudioCandidate>,
        val dashManifestUrl: String?,
        val hadResponse: Boolean
    )

    /*
     * These models intentionally contain only the InnerTube fields used by
     * the provider. CloudStream's parsedSafe() ignores the large number of
     * unrelated player-response fields returned by YouTube.
     */
    private data class InnerTubePlayerResponse(
        val streamingData: InnerTubeStreamingData? = null
    )

    private data class InnerTubeStreamingData(
        val formats: List<InnerTubeFormat>? = null,
        val adaptiveFormats: List<InnerTubeFormat>? = null,
        val dashManifestUrl: String? = null
    )

    private data class InnerTubeFormat(
        val url: String? = null,
        val mimeType: String? = null,
        val width: Int? = null,
        val height: Int? = null,
        val bitrate: Int? = null
    )

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (data.isBlank()) {
            return false
        }

        val original = data.trim()
        val canonical = canonicalYouTubeUrl(original)
        val directUrls = linkedSetOf(canonical, original)

        /*
         * PRIMARY PATH
         *
         * Keep the same proven playback architecture as the working
         * YouTube provider: NewPipe -> StreamInfo -> DASH/HLS.
         *
         * The critical resolution source is the DASH MPD. When it exists,
         * publish it directly and stop there. This prevents a legacy 360p
         * progressive/InnerTube source from becoming the preferred source.
         */
        for (videoUrl in directUrls) {
            try {
                val extractor = service.getStreamExtractor(videoUrl)
                extractor.fetchPage()

                val info = StreamInfo.getInfo(extractor)

                val isLive =
                    info.streamType
                        ?.name
                        ?.contains("LIVE", ignoreCase = true) == true

                if (isLive) {
                    val hls =
                        runCatching { info.hlsUrl }
                            .getOrNull()

                    if (!hls.isNullOrBlank()) {
                        callback(
                            newExtractorLink(
                                source = name,
                                name = "$name Live",
                                url = hls,
                                type = ExtractorLinkType.M3U8
                            ) {
                                referer = "https://www.youtube.com/"
                                headers = mapOf(
                                    "User-Agent" to WEB_USER_AGENT
                                )
                                quality = Qualities.Unknown.value
                            }
                        )
                        return true
                    }

                    continue
                }

                /*
                 * VOD -> DASH.
                 * This exactly follows the working YouTube provider's
                 * resolution path.
                 */
                val dash =
                    runCatching { info.dashMpdUrl }
                        .getOrNull()

                if (!dash.isNullOrBlank()) {
                    callback(
                        newExtractorLink(
                            source = name,
                            name = "$name Adaptive (YouTube)",
                            url = dash,
                            type = ExtractorLinkType.DASH
                        ) {
                            referer = "https://www.youtube.com/"
                            headers = mapOf(
                                "User-Agent" to WEB_USER_AGENT
                            )
                            quality = Qualities.Unknown.value
                        }
                    )
                    return true
                }

                /*
                 * HLS fallback only when the adaptive DASH manifest is not
                 * available for this response.
                 */
                val hls =
                    runCatching { info.hlsUrl }
                        .getOrNull()

                if (!hls.isNullOrBlank()) {
                    callback(
                        newExtractorLink(
                            source = name,
                            name = "$name HLS",
                            url = hls,
                            type = ExtractorLinkType.M3U8
                        ) {
                            referer = "https://www.youtube.com/"
                            headers = mapOf(
                                "User-Agent" to WEB_USER_AGENT
                            )
                            quality = Qualities.Unknown.value
                        }
                    )
                    return true
                }
            } catch (_: Exception) {
                // Continue to the next URL/fallback.
            }
        }

        /*
         * SECONDARY RESOLUTION PATH
         *
         * Only reached when NewPipe could not expose a DASH/HLS source.
         * Keep the existing InnerTube implementation from the stable file
         * so direct 1080p/1440p/2160p/4320p streams can still be used when
         * YouTube actually returns them.
         */
        val videoId = videoIdFromUrl(canonical)

        if (!videoId.isNullOrBlank()) {
            val innerTube =
                runCatching {
                    extractInnerTubeFormats(
                        videoId = videoId
                    )
                }.getOrNull()

            if (innerTube != null) {
                val emitted =
                    runCatching {
                        emitInnerTubeResolutionSources(
                            result = innerTube,
                            callback = callback
                        )
                    }.getOrDefault(false)

                if (emitted) {
                    return true
                }
            }
        }

        /*
         * FINAL PLAYBACK FALLBACK
         *
         * Preserve the original provider's CloudStream extractor fallback.
         */
        val fallbackUrls =
            linkedSetOf(
                canonical,
                mobileYouTubeUrl(canonical),
                noCookieYouTubeUrl(canonical),
                original
            )

        for (videoUrl in fallbackUrls) {
            var found = false

            runCatching {
                loadExtractor(
                    videoUrl,
                    subtitleCallback
                ) { link ->
                    found = true
                    callback(link)
                }
            }

            if (found) {
                return true
            }
        }

        return false
    }
    private suspend fun extractInnerTubeFormats(
        videoId: String
    ): InnerTubeResult? {
        /*
         * Read the watch page only to obtain the current public InnerTube
         * key/client version/visitor data. If the page request fails, the
         * player requests still continue with a keyless/default context.
         */
        val page =
            runCatching {
                app.get(
                    "https://www.youtube.com/watch?v=$videoId",
                    headers =
                        mapOf(
                            "User-Agent" to
                                WEB_USER_AGENT,
                            "Accept-Language" to
                                "en-US,en;q=0.9"
                        )
                ).text
            }.getOrNull()

        val apiKey =
            page?.let {
                extractQuotedPageValue(
                    html = it,
                    key = "INNERTUBE_API_KEY"
                )
            }

        val webVersion =
            page?.let {
                extractQuotedPageValue(
                    html = it,
                    key = "INNERTUBE_CLIENT_VERSION"
                )
            }
                ?: "2.20260101.00.00"

        val visitorData =
            page?.let {
                extractQuotedPageValue(
                    html = it,
                    key = "VISITOR_DATA"
                )
            }


        val clients =
            listOf(
                InnerTubeClient(
                    name = "WEB_EMBEDDED_PLAYER",
                    version = webVersion,
                    userAgent = WEB_USER_AGENT,
                    isEmbedded = true
                ),
                InnerTubeClient(
                    name = "TVHTML5",
                    version = "7.20250129.15.00",
                    userAgent = TVHTML5_USER_AGENT
                ),
                InnerTubeClient(
                    name = "WEB",
                    version = webVersion,
                    userAgent = WEB_USER_AGENT
                ),
                InnerTubeClient(
                    name = "ANDROID",
                    version = "21.08.266",
                    userAgent =
                        "com.google.android.youtube/21.08.266 " +
                            "(Linux; U; Android 11) gzip"
                )
            )

        val videoCandidates =
            mutableListOf<InnerTubeVideoCandidate>()

        val audioCandidates =
            mutableListOf<InnerTubeAudioCandidate>()

        var dashManifestUrl:
            String? = null

        var hadResponse =
            false

        for (client in clients) {
            val result =
                runCatching {
                    requestInnerTubePlayer(
                        videoId = videoId,
                        apiKey = apiKey,
                        visitorData = visitorData,
                        client = client
                    )
                }.getOrNull()
                    ?: continue

            hadResponse =
                hadResponse || result.hadResponse

            videoCandidates.addAll(
                result.videoCandidates
            )

            audioCandidates.addAll(
                result.audioCandidates
            )

            if (
                dashManifestUrl.isNullOrBlank() &&
                !result.dashManifestUrl.isNullOrBlank()
            ) {
                dashManifestUrl =
                    result.dashManifestUrl
            }

            /*
             * Do not stop after 1080p. Different InnerTube clients can
             * expose different adaptive representations. All client
             * responses are therefore merged before publishing sources.
             */
        }

        if (
            !hadResponse &&
            videoCandidates.isEmpty() &&
            audioCandidates.isEmpty()
        ) {
            return null
        }

        return InnerTubeResult(
            videoCandidates =
                videoCandidates
                    .distinctBy {
                        Triple(
                            it.url,
                            it.height,
                            it.hasAudio
                        )
                    },
            audioCandidates =
                audioCandidates
                    .distinctBy {
                        it.url
                    },
            dashManifestUrl =
                dashManifestUrl,
            hadResponse =
                hadResponse
        )
    }

    private suspend fun requestInnerTubePlayer(
        videoId: String,
        apiKey: String?,
        visitorData: String?,
        client: InnerTubeClient
    ): InnerTubeResult {
        val endpoint =
            buildString {
                append(
                    "https://www.youtube.com/youtubei/v1/player"
                )
                append(
                    "?prettyPrint=false"
                )

                if (!apiKey.isNullOrBlank()) {
                    append(
                        "&key="
                    )
                    append(
                        java.net.URLEncoder.encode(
                            apiKey,
                            "UTF-8"
                        )
                    )
                }
            }

        val visitorPart =
            if (!visitorData.isNullOrBlank()) {
                ",\"visitorData\":\"${escapeJson(visitorData)}\""
            } else {
                ""
            }

        val embeddedPart =
            if (client.isEmbedded) {
                ",\"clientScreen\":\"EMBED\""
            } else {
                ""
            }

        val thirdPartyPart =
            if (client.isEmbedded) {
                ",\"thirdParty\":{\"embedUrl\":\"https://www.youtube.com/embed/$videoId\"}"
            } else {
                ""
            }

        val payload =
            """
            {
              "context": {
                "client": {
                  "hl": "en",
                  "gl": "IN",
                  "clientName": "${escapeJson(client.name)}",
                  "clientVersion": "${escapeJson(client.version)}"$embeddedPart$visitorPart
                }$thirdPartyPart
              },
              "videoId": "${escapeJson(videoId)}",
              "contentCheckOk": true,
              "racyCheckOk": true,
              "playbackContext": {
                "contentPlaybackContext": {
                  "html5Preference": "HTML5_PREF_WANTS"
                }
              }
            }
            """.trimIndent()

        val body =
            payload.toRequestBody(
                RequestBodyTypes.JSON
                    .toMediaTypeOrNull()
            )

        val response =
            app.post(
                endpoint,
                requestBody = body,
                headers =
                    mapOf(
                        "Content-Type" to
                            "application/json",
                        "User-Agent" to
                            client.userAgent,
                        "Accept-Language" to
                            "en-US,en;q=0.9",
                        "Origin" to
                            "https://www.youtube.com",
                        "Referer" to
                            "https://www.youtube.com/"
                    )
            )

        val parsed =
            runCatching {
                response.parsedSafe<InnerTubePlayerResponse>()
            }.getOrNull()

        val streamingData =
            parsed?.streamingData
                ?: return InnerTubeResult(
                    videoCandidates = emptyList(),
                    audioCandidates = emptyList(),
                    dashManifestUrl = null,
                    hadResponse = true
                )

        val videoCandidates =
            mutableListOf<InnerTubeVideoCandidate>()

        val audioCandidates =
            mutableListOf<InnerTubeAudioCandidate>()

        fun consumeFormats(
            formats: List<InnerTubeFormat>?
        ) {
            for (item in formats.orEmpty()) {
                val url =
                    item.url
                        ?.trim()
                        .orEmpty()

                if (
                    url.isBlank() ||
                    !url.startsWith(
                        "http",
                        ignoreCase = true
                    )
                ) {
                    continue
                }

                val mimeType =
                    item.mimeType
                        ?.trim()
                        .orEmpty()

                val bitrate =
                    item.bitrate
                        ?: 0

                val height =
                    item.height
                        ?: 0

                if (
                    mimeType.startsWith(
                        "audio/",
                        ignoreCase = true
                    )
                ) {
                    audioCandidates.add(
                        InnerTubeAudioCandidate(
                            url = url,
                            bitrate = bitrate,
                            userAgent =
                                client.userAgent
                        )
                    )
                    continue
                }

                if (
                    !mimeType.startsWith(
                        "video/",
                        ignoreCase = true
                    ) ||
                    height <= 0
                ) {
                    continue
                }

                val codecs =
                    mimeType
                        .substringAfter(
                            "codecs=",
                            ""
                        )
                        .lowercase()

                val hasAudio =
                    codecs.contains(
                        "mp4a"
                    ) ||
                        codecs.contains(
                            "opus"
                        ) ||
                        codecs.contains(
                            "vorbis"
                        )

                videoCandidates.add(
                    InnerTubeVideoCandidate(
                        url = url,
                        height = height,
                        bitrate = bitrate,
                        hasAudio = hasAudio,
                        userAgent =
                            client.userAgent,
                        clientName =
                            client.name
                    )
                )
            }
        }

        consumeFormats(
            streamingData.formats
        )

        consumeFormats(
            streamingData.adaptiveFormats
        )

        return InnerTubeResult(
            videoCandidates =
                videoCandidates,
            audioCandidates =
                audioCandidates,
            dashManifestUrl =
                streamingData.dashManifestUrl
                    ?.trim()
                    ?.ifBlank {
                        null
                    },
            hadResponse =
                true
        )
    }

    /*
     * ============================================================
     * PUBLISH INNER TUBE SOURCES
     * ============================================================
     */

    private suspend fun emitInnerTubeResolutionSources(
        result: InnerTubeResult,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (
            result.videoCandidates.isEmpty() &&
            result.dashManifestUrl.isNullOrBlank()
        ) {
            return false
        }

        /*
         * Build audio tracks once, preferring the highest bitrate URL
         * per exact URL and limiting duplicates.
         */
        /*
         * IMPORTANT: newAudioFile() is a suspend function. Do not call it
         * from a collection transformation lambda. Build the list inside
         * this suspend function instead so Kotlin can keep the coroutine
         * context correctly.
         */
        val audioFiles =
            mutableListOf<AudioFile>()

        val audioCandidates =
            result.audioCandidates
                .asSequence()
                .sortedByDescending {
                    it.bitrate
                }
                .distinctBy {
                    it.url
                }
                .toList()

        for (audio in audioCandidates) {
            try {
                val audioFile =
                    newAudioFile(
                        audio.url
                    )

                if (audioFiles.none {
                        it.url == audioFile.url
                    }) {
                    audioFiles.add(audioFile)
                }
            } catch (_: Exception) {
                // Ignore a bad audio variant and keep all valid variants.
            }
        }

        val bestPerHeight =
            result.videoCandidates
                .asSequence()
                .filter {
                    it.height > 0
                }
                .groupBy {
                    it.height
                }
                .mapNotNull { (height, sameHeight) ->
                    sameHeight
                        .sortedWith(
                            compareByDescending<InnerTubeVideoCandidate> {
                                it.hasAudio
                            }
                                .thenByDescending {
                                    it.bitrate
                                }
                        )
                        .firstOrNull()
                        ?.let {
                            height to it
                        }
                }
                .sortedBy {
                    it.first
                }
                .toList()

        var emitted =
            false

        for ((height, candidate) in bestPerHeight) {
            /*
             * A video-only format must have a usable audio stream.
             * Muxed formats work without one.
             */
            if (
                !candidate.hasAudio &&
                audioFiles.isEmpty()
            ) {
                continue
            }

            val label =
                when {
                    height >= 4320 ->
                        "8K (${height}p)"

                    height >= 2160 ->
                        "4K (${height}p)"

                    height >= 1440 ->
                        "2K (${height}p)"

                    else ->
                        "${height}p"
                }

            val fullName =
                if (candidate.hasAudio) {
                    "$name $label"
                } else {
                    "$name $label Adaptive"
                }

            callback(
                newExtractorLink(
                    source = name,
                    name = fullName,
                    url = candidate.url,
                    type = ExtractorLinkType.VIDEO
                ) {
                    referer =
                        "https://www.youtube.com/"

                    headers =
                        mapOf(
                            "User-Agent" to
                                candidate.userAgent
                        )

                    quality =
                        height

                    if (!candidate.hasAudio) {
                        this.audioTracks =
                            audioFiles
                    }
                }
            )

            emitted =
                true
        }

        /*
         * If InnerTube supplied a valid adaptive manifest but direct URLs
         * were not exposed, keep the DASH source as a final adaptive path.
         */
        if (
            !emitted &&
            !result.dashManifestUrl.isNullOrBlank()
        ) {
            callback(
                newExtractorLink(
                    source = name,
                    name = "$name Adaptive (YouTube)",
                    url =
                        result.dashManifestUrl,
                    type = ExtractorLinkType.DASH
                ) {
                    referer =
                        "https://www.youtube.com/"

                    headers =
                        mapOf(
                            "User-Agent" to
                                WEB_USER_AGENT
                        )

                    quality =
                        Qualities.Unknown.value
                }
            )

            emitted =
                true
        }

        return emitted
    }

    private fun escapeJson(
        value: String
    ): String {
        return buildString {
            for (char in value) {
                when (char) {
                    '\\' ->
                        append("\\\\")
                    '"' ->
                        append("\\\"")
                    '\n' ->
                        append("\\n")
                    '\r' ->
                        append("\\r")
                    '\t' ->
                        append("\\t")
                    else ->
                        append(char)
                }
            }
        }
    }

    private fun extractQuotedPageValue(
        html: String,
        key: String
    ): String? {
        val patterns =
            listOf(
                Regex(
                    "\"$key\"\\s*:\\s*\"([^\"]+)\""
                ),
                Regex(
                    "\\\"$key\\\"\\s*:\\s*\\\"([^\\\"]+)\\\""
                ),
                Regex(
                    "$key\\s*:\\s*\"([^\"]+)\""
                )
            )

        for (pattern in patterns) {
            val value =
                pattern
                    .find(html)
                    ?.groupValues
                    ?.getOrNull(1)
                    ?.trim()
                    ?.takeIf {
                        it.isNotBlank()
                    }

            if (value != null) {
                return value
            }
        }

        return null
    }

    /*
     * ============================================================
     * URL NORMALIZATION
     * ============================================================
     *
     * Handles:
     *   watch?v=
     *   &v=
     *   youtu.be/
     *   /shorts/
     *   /live/
     *   /embed/
     *   URL-encoded attribution links
     */

    private fun canonicalYouTubeUrl(
        url: String
    ): String {
        var value =
            url.trim()

        if (value.isBlank()) {
            return value
        }

        value =
            runCatching {
                URLDecoder.decode(
                    value,
                    "UTF-8"
                )
            }.getOrElse {
                value
            }

        val id =
            videoIdFromUrl(value)

        return if (
            !id.isNullOrBlank()
        ) {
            "https://www.youtube.com/watch?v=$id"
        } else {
            value
        }
    }

    private fun videoIdFromUrl(
        url: String?
    ): String? {
        if (url.isNullOrBlank()) {
            return null
        }

        var value =
            url.trim()

        value =
            runCatching {
                URLDecoder.decode(
                    value,
                    "UTF-8"
                )
            }.getOrElse {
                value
            }

        val patterns =
            listOf(
                Regex(
                    "[?&]v=([A-Za-z0-9_-]{6,})"
                ),
                Regex(
                    "youtu\\.be/([A-Za-z0-9_-]{6,})"
                ),
                Regex(
                    "/shorts/([A-Za-z0-9_-]{6,})"
                ),
                Regex(
                    "/live/([A-Za-z0-9_-]{6,})"
                ),
                Regex(
                    "/embed/([A-Za-z0-9_-]{6,})"
                )
            )

        for (pattern in patterns) {
            val id =
                pattern
                    .find(value)
                    ?.groupValues
                    ?.getOrNull(1)
                    ?.trim()

            if (
                !id.isNullOrBlank()
            ) {
                return id
            }
        }

        return null
    }

    private fun mobileYouTubeUrl(
        canonical: String
    ): String {
        val id =
            videoIdFromUrl(canonical)
                ?: return canonical

        return "https://m.youtube.com/watch?v=$id"
    }

    private fun noCookieYouTubeUrl(
        canonical: String
    ): String {
        val id =
            videoIdFromUrl(canonical)
                ?: return canonical

        return "https://www.youtube-nocookie.com/embed/$id"
    }

    /*
     * ============================================================
     * BASIC HELPERS
     * ============================================================
     */


}
