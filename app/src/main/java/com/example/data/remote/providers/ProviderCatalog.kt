package com.example.data.remote.providers

enum class ProviderBackend {
    MIRURO,
    NATIVE
}

typealias ProviderSourceKind = ProviderBackend

data class ProviderDescriptor(
    val id: String,
    val displayName: String,
    val backend: ProviderBackend,
    val isEmbed: Boolean = false,
    val isAdult: Boolean = false,
    val isFast: Boolean = false,
    val declaredLanguage: String? = null,
    val defaultAudioTypes: List<String> = listOf("Sub", "Dub"),
    val priority: Int = 50
) {
    val label: String get() = displayName
    val sourceKind: ProviderBackend get() = backend
    val supportsSub: Boolean get() = defaultAudioTypes.any { it.equals("Sub", ignoreCase = true) }
    val supportsDub: Boolean get() = defaultAudioTypes.any { it.equals("Dub", ignoreCase = true) }
}

/**
 * Unified 43-server registry ported from anilifecommunity/android-and-tv:
 * - 14 Miruro servers (bee, sun, pewe, hop, ally, kiwi, moo, bonk, knob, nun, bun, cog, twin, telli)
 * - 26 SFW Anivexa/Native extractors
 * - 3 Optional 18+ servers (hanime, hentaihaven, hstream) gated off by default
 */
object ProviderCatalog {

    val miruroKeys = setOf(
        "bee", "sun", "pewe", "hop", "ally", "kiwi", "moo", "bonk", "knob",
        "nun", "bun", "cog", "twin", "telli"
    )

    val miruroEmbedKeys = setOf("nun", "bun", "cog", "twin")

    val adultKeys = setOf("hanime", "hentaihaven", "hstream")

    val defaultPriority = listOf("bee", "anichan", "anikoto", "anipm", "zoko", "animepahe", "xfdm")

    val fastNativeProviders = listOf(
        "anipm", "anichan", "zoko", "anikoto", "allanime", "anizone", "animeheaven"
    )

    val descriptors: List<ProviderDescriptor> = listOf(
        // Leaders & Fast Miruro
        ProviderDescriptor("bee", "Bee (Miruro)", ProviderBackend.MIRURO, isFast = true, priority = 1),
        ProviderDescriptor("anichan", "AniChan", ProviderBackend.NATIVE, isFast = true, priority = 2),
        ProviderDescriptor("anikoto", "AniKoto (MegaPlay)", ProviderBackend.NATIVE, isFast = true, priority = 3),
        ProviderDescriptor("anipm", "Ani.pm", ProviderBackend.NATIVE, isFast = true, priority = 4),
        ProviderDescriptor("zoko", "Zoko", ProviderBackend.NATIVE, isFast = true, priority = 5),
        ProviderDescriptor("animepahe", "AnimePahe", ProviderBackend.NATIVE, priority = 6),
        ProviderDescriptor("xfdm", "Lili (XFDM)", ProviderBackend.NATIVE, defaultAudioTypes = listOf("Sub"), priority = 7),

        // Remaining Miruro Servers (14 total)
        ProviderDescriptor("sun", "Sun (Miruro)", ProviderBackend.MIRURO, isFast = true, priority = 8),
        ProviderDescriptor("pewe", "Pewe (Miruro)", ProviderBackend.MIRURO, isFast = true, priority = 9),
        ProviderDescriptor("hop", "Hop (Miruro)", ProviderBackend.MIRURO, isFast = true, priority = 10),
        ProviderDescriptor("ally", "Ally (Miruro)", ProviderBackend.MIRURO, isFast = true, priority = 11),
        ProviderDescriptor("kiwi", "Kiwi (Miruro)", ProviderBackend.MIRURO, isFast = true, priority = 12),
        ProviderDescriptor("moo", "Moo (Miruro)", ProviderBackend.MIRURO, isFast = true, priority = 13),
        ProviderDescriptor("bonk", "Bonk (Miruro)", ProviderBackend.MIRURO, isFast = true, priority = 14),
        ProviderDescriptor("knob", "Knob (Miruro)", ProviderBackend.MIRURO, priority = 15),
        ProviderDescriptor("twin", "Twin (VidHide/Vibe)", ProviderBackend.MIRURO, isEmbed = true, isFast = true, priority = 16),
        ProviderDescriptor("nun", "Nun (Embed)", ProviderBackend.MIRURO, isEmbed = true, priority = 17),
        ProviderDescriptor("bun", "Bun (Embed)", ProviderBackend.MIRURO, isEmbed = true, priority = 18),
        ProviderDescriptor("cog", "Cog (Embed)", ProviderBackend.MIRURO, isEmbed = true, priority = 19),
        ProviderDescriptor("telli", "Telli (Miruro)", ProviderBackend.MIRURO, priority = 20),

        // Remaining Native / Anivexa SFW Servers (26 total)
        ProviderDescriptor("allanime", "MKissa (AllAnime)", ProviderBackend.NATIVE, isFast = true, priority = 21),
        ProviderDescriptor("anizone", "AniZone", ProviderBackend.NATIVE, isFast = true, defaultAudioTypes = listOf("Sub"), priority = 22),
        ProviderDescriptor("animeheaven", "AnimeHeaven", ProviderBackend.NATIVE, isFast = true, priority = 23),
        ProviderDescriptor("kaa", "KickAssAnime", ProviderBackend.NATIVE, priority = 24),
        ProviderDescriptor("animeonsen", "AnimeOnsen (DASH)", ProviderBackend.NATIVE, defaultAudioTypes = listOf("Sub"), priority = 25),
        ProviderDescriptor("animekai", "AnimeKai", ProviderBackend.NATIVE, priority = 26),
        ProviderDescriptor("reanime", "Reanime (Flixcloud)", ProviderBackend.NATIVE, priority = 27),
        ProviderDescriptor("animegg", "AnimeGG", ProviderBackend.NATIVE, priority = 28),
        ProviderDescriptor("anineko", "AniNeko", ProviderBackend.NATIVE, priority = 29),
        ProviderDescriptor("2dhive", "2Dhive (BabaStream)", ProviderBackend.NATIVE, priority = 30),
        ProviderDescriptor("uniquestream", "UniqueStream", ProviderBackend.NATIVE, priority = 31),
        ProviderDescriptor("anidbapp", "AniDB App", ProviderBackend.NATIVE, priority = 32),
        ProviderDescriptor("rareanimes", "RareAnimes", ProviderBackend.NATIVE, priority = 33),
        ProviderDescriptor("animedekho", "AnimeDekho", ProviderBackend.NATIVE, priority = 34),
        ProviderDescriptor("toonhub", "ToonHub4u", ProviderBackend.NATIVE, priority = 35),
        ProviderDescriptor("animekhor", "AnimeKhor (Donghua)", ProviderBackend.NATIVE, defaultAudioTypes = listOf("Sub"), priority = 36),
        ProviderDescriptor("kartoons", "Kartoons (Hindi)", ProviderBackend.NATIVE, declaredLanguage = "Hindi", defaultAudioTypes = listOf("Dub"), priority = 37),
        ProviderDescriptor("animeav1", "AnimeAV1 (Español)", ProviderBackend.NATIVE, declaredLanguage = "Spanish", priority = 38),
        ProviderDescriptor("rift", "AnimeRift (Arabic)", ProviderBackend.NATIVE, declaredLanguage = "Arabic", priority = 39),
        ProviderDescriptor("onepace", "One Pace", ProviderBackend.NATIVE, defaultAudioTypes = listOf("Sub"), priority = 40),

        // Optional 18+ Servers (hidden unless enabled in Player Settings)
        ProviderDescriptor("hanime", "Hanime", ProviderBackend.NATIVE, isAdult = true, defaultAudioTypes = listOf("Sub"), priority = 90),
        ProviderDescriptor("hentaihaven", "Hentai Haven", ProviderBackend.NATIVE, isAdult = true, defaultAudioTypes = listOf("Sub"), priority = 91),
        ProviderDescriptor("hstream", "HStream (DASH)", ProviderBackend.NATIVE, isAdult = true, defaultAudioTypes = listOf("Sub"), priority = 92)
    )

    private val byId = descriptors.associateBy { it.id }

    fun get(providerId: String): ProviderDescriptor? = byId[providerId.lowercase()]

    fun findById(providerId: String): ProviderDescriptor? = get(providerId)

    fun label(providerId: String): String =
        get(providerId)?.displayName ?: providerId.replaceFirstChar { it.uppercase() }

    fun selectableProviders(includeAdult: Boolean): List<ProviderDescriptor> =
        if (includeAdult) descriptors else descriptors.filterNot { it.isAdult }

    fun serversForSettings(showAdultServers: Boolean): List<ProviderDescriptor> =
        selectableProviders(showAdultServers)

    fun isMiruro(providerId: String): Boolean = providerId.lowercase() in miruroKeys

    fun isMiruroEmbed(providerId: String): Boolean = providerId.lowercase() in miruroEmbedKeys
}
