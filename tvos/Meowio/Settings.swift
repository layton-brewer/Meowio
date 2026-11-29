import Foundation
import SwiftUI

enum StreamMode: String, Codable, CaseIterable, Identifiable {
    case smart, manual
    var id: String { rawValue }
    var title: String { self == .smart ? "Smart" : "Manual" }
}

enum LiveSourceType: String, Codable { case m3u, xtream }

/// Debrid services that can turn torrent results into direct links, like Direct Debrid on Android TV.
enum DebridService: String, Codable, CaseIterable, Identifiable {
    case none, realDebrid, torbox, premiumize
    var id: String { rawValue }
    var title: String {
        switch self {
        case .none: return "None"
        case .realDebrid: return "Real-Debrid"
        case .torbox: return "TorBox"
        case .premiumize: return "Premiumize"
        }
    }
}

/// A playlist or provider login the user added for Live TV. With none added, the built-in free channels show.
struct LiveSource: Codable, Hashable, Identifiable {
    var type: LiveSourceType = .m3u
    var url: String = ""
    var username: String = ""
    var password: String = ""
    var guideUrl: String = ""
    var name: String = ""
    var enabled: Bool = true

    init(type: LiveSourceType = .m3u, url: String = "", username: String = "", password: String = "",
         guideUrl: String = "", name: String = "", enabled: Bool = true) {
        self.type = type; self.url = url; self.username = username; self.password = password
        self.guideUrl = guideUrl; self.name = name; self.enabled = enabled
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        type = (try? c.decode(LiveSourceType.self, forKey: .type)) ?? .m3u
        url = (try? c.decode(String.self, forKey: .url)) ?? ""
        username = (try? c.decode(String.self, forKey: .username)) ?? ""
        password = (try? c.decode(String.self, forKey: .password)) ?? ""
        guideUrl = (try? c.decode(String.self, forKey: .guideUrl)) ?? ""
        name = (try? c.decode(String.self, forKey: .name)) ?? ""
        enabled = (try? c.decode(Bool.self, forKey: .enabled)) ?? true
    }

    /// Stable id for this playlist, the same one the Android apps use.
    var key: String {
        let text = "\(type.rawValue)|\(url.trimmingCharacters(in: .whitespaces))|\(username.trimmingCharacters(in: .whitespaces))"
        var h: Int32 = 0
        for u in text.utf16 { h = h &* 31 &+ Int32(bitPattern: UInt32(u)) }
        return String(UInt32(bitPattern: h), radix: 36)
    }
    var id: String { key }
    var isEmpty: Bool { url.trimmingCharacters(in: .whitespaces).isEmpty }

    var label: String {
        let n = name.trimmingCharacters(in: .whitespaces)
        if !n.isEmpty { return n }
        let host = URLComponents(string: type == .xtream ? XtreamApi.normalizeServer(url) : url)?.host ?? url
        return host.isEmpty ? (type == .xtream ? "Xtream login" : "Playlist") : host
    }
}

/// How subtitles look. Same ranges and defaults as the Android TV player settings.
struct SubtitleStyle: Codable, Equatable {
    var size = 100            // 50...200 percent
    var verticalOffset = 5    // -20...50
    var bold = false
    var textColor: UInt32 = 0xFFFFFFFF
    var backgroundColor: UInt32 = 0x00000000
    var outline = true
    var outlineColor: UInt32 = 0xFF000000
    /// Optional so styles saved before this setting existed still decode.
    var outlineWidthSetting: Int? = nil
    /// 1...5, like the Android TV player's Outline width.
    var outlineWidth: Int {
        get { min(5, max(1, outlineWidthSetting ?? 2)) }
        set { outlineWidthSetting = min(5, max(1, newValue)) }
    }

    /// mpv's #AARRGGBB form.
    static func hex(_ argb: UInt32) -> String { String(format: "#%08X", argb) }

    /// Colour choices offered in Settings, as ARGB.
    static let colors: [(name: String, argb: UInt32)] = [
        ("White", 0xFFFFFFFF), ("Yellow", 0xFFFFEB3B), ("Cyan", 0xFF00E5FF), ("Green", 0xFF76FF03),
        ("Black", 0xFF000000), ("None", 0x00000000), ("Dim black", 0x99000000)
    ]
}

/// Colour themes. Every one of them matches a base theme of the Android apps (Meowio is their Violet).
/// Android TV's three Home layouts.
enum HomeLayout: String, Codable, CaseIterable, Identifiable {
    case modern, classic, grid
    var id: String { rawValue }
    var title: String {
        switch self {
        case .modern: return "Modern"
        case .classic: return "Classic"
        case .grid: return "Grid"
        }
    }
}

enum MeowioTheme: String, Codable, CaseIterable, Identifiable {
    case meowio, ocean, emerald, amber, rose, crimson, sunset, aurora, midnight, white, custom
    var id: String { rawValue }
    var title: String { rawValue.capitalized }

    /// The custom theme's colours, set in Settings > Appearance (hex, like Android TV's custom theme editor).
    static var customAccentHex: String { ProfileScope.defaults.string(forKey: "customAccent") ?? "#FF5C9E" }
    static var customBackgroundHex: String { ProfileScope.defaults.string(forKey: "customBackground") ?? "#120A14" }

    var accent: Color {
        switch self {
        case .custom: return Color(hex: Self.customAccentHex) ?? .pink
        case .meowio: return Color(red: 0.69, green: 0.45, blue: 0.95)
        case .ocean: return Color(red: 0.22, green: 0.60, blue: 0.95)
        case .emerald: return Color(red: 0.20, green: 0.78, blue: 0.52)
        case .amber: return Color(red: 0.98, green: 0.70, blue: 0.20)
        case .rose: return Color(red: 0.95, green: 0.42, blue: 0.58)
        case .sunset: return Color(red: 1.0, green: 0.42, blue: 0.37)
        case .aurora: return Color(red: 0.22, green: 0.72, blue: 0.91)
        case .midnight: return Color(red: 0.33, green: 0.41, blue: 1.0)
        case .crimson: return Color(red: 0.90, green: 0.22, blue: 0.21)
        case .white: return Color(red: 0.96, green: 0.96, blue: 0.96)
        }
    }

    var background: Color {
        switch self {
        case .custom: return Color(hex: Self.customBackgroundHex) ?? .black
        case .meowio: return Color(red: 0.07, green: 0.05, blue: 0.11)
        case .ocean: return Color(red: 0.04, green: 0.07, blue: 0.11)
        case .emerald: return Color(red: 0.04, green: 0.09, blue: 0.07)
        case .amber: return Color(red: 0.10, green: 0.08, blue: 0.04)
        case .rose: return Color(red: 0.10, green: 0.06, blue: 0.08)
        case .sunset: return Color(red: 0.063, green: 0.043, blue: 0.043)
        case .aurora: return Color(red: 0.035, green: 0.055, blue: 0.063)
        case .midnight: return Color(red: 0.027, green: 0.031, blue: 0.059)
        case .crimson: return Color(red: 0.09, green: 0.05, blue: 0.05)
        case .white: return Color(red: 0.05, green: 0.05, blue: 0.05)
        }
    }
}

/// Everything the user can change. Defaults match the Android TV app: Smart selection, auto-next,
/// same-release preference, preloading and six silent source switches per title.
@MainActor
final class SettingsStore: ObservableObject {
    @Published var addons: [String] { didSet { save() } }
    @Published var streamMode: StreamMode { didSet { save() } }
    @Published var autoNext: Bool { didSet { save() } }
    /// "Are you still watching?" after this many auto-played episodes in a row (off by default, like Android TV).
    @Published var stillWatching: Bool { didSet { save() } }
    @Published var stillWatchingAfter: Int { didSet { save() } }
    @Published var sameRelease: Bool { didSet { save() } }
    @Published var preloadNext: Bool { didSet { save() } }
    @Published var failoverEnabled: Bool { didSet { save() } }
    @Published var maxSwitches: Int { didSet { save() } }
    @Published var startupTimeout: Int { didSet { save() } }
    @Published var pinnedSources: [String] { didSet { save() } }
    @Published var theme: MeowioTheme { didSet { save() } }
    /// Live TV playlists and logins. Empty means the built-in free channels.
    @Published var liveSources: [LiveSource] { didSet { save() } }
    /// Live TV VPN: an HTTP proxy used only by Live TV playback, never by debrid or anything else.
    /// It is used while a channel plays and dropped as soon as playback leaves Live TV.
    @Published var liveVpnEnabled: Bool { didSet { save() } }
    @Published var liveVpnProxy: String { didSet { save() } }
    @Published var liveTabVisible: Bool { didSet { save() } }
    @Published var aiKey: String { didSet { save() } }
    @Published var aiModel: String { didSet { save() } }
    /// Optional TMDB key for collections built from TMDB and for trailers. Stays on this device.
    @Published var tmdbKey: String { didSet { save() } }
    @Published var debridService: DebridService { didSet { save() } }
    @Published var debridKey: String { didSet { save() } }
    /// Preferred audio and subtitle languages as ISO 639-1 codes. Empty means the file's default.
    @Published var audioLanguage: String { didSet { save() } }
    @Published var subtitleLanguage: String { didSet { save() } }
    @Published var subtitlesOn: Bool { didSet { save() } }
    /// Automatic subtitle sync. Off by default; it never turns subtitles on, it only fixes their timing.
    @Published var autoSubtitleSync: Bool { didSet { save() } }
    @Published var skipIntro: Bool { didSet { save() } }
    @Published var upNextCard: Bool { didSet { save() } }
    @Published var heroTrailers: Bool { didSet { save() } }
    /// Subtitle look, the same options as the Android TV player (size in percent, colours as ARGB).
    @Published var subtitleStyle: SubtitleStyle { didSet { save() } }
    /// Home catalog order and hidden catalogs, by catalog key (add-on|type|id), like Android TV's Catalog order screen.
    /// An empty order follows the add-on order.
    @Published var homeCatalogOrder: [String] { didSet { save() } }
    @Published var disabledHomeCatalogs: [String] { didSet { save() } }
    /// Android TV's Layout settings for Home.
    @Published var showHero: Bool { didSet { save() } }
    @Published var showContinueWatching: Bool { didSet { save() } }
    @Published var posterLabels: Bool { didSet { save() } }
    /// Season posters in the details page's season tabs (Android TV's Layout setting, off by default).
    @Published var seasonPosters: Bool { didSet { save() } }
    /// Content warnings (parents guide) when playback starts, on by default like the other apps.
    @Published var contentWarnings: Bool { didSet { save() } }
    /// Custom poster source URL pattern (see CustomPosterSource). Empty uses the add-on's posters.
    @Published var customPosterPattern: String { didSet { save() } }
    @Published var hideUnreleased: Bool { didSet { save() } }
    @Published var homeLayout: HomeLayout { didSet { save() } }
    /// Landscape Poster Mode: wide backdrop cards instead of portrait posters.
    @Published var landscapePosters: Bool { didSet { save() } }
    /// Ambient mode: minutes of no remote use on Home before a backdrop slideshow starts. 0 is off.
    @Published var ambientMinutes: Int { didSet { save() } }
    @Published var customAccent: String { didSet { save() } }
    @Published var customBackground: String { didSet { save() } }

    /// Storage for this profile, and for its add-ons (the main profile's when it shares them).
    private let store: UserDefaults
    private let addonStore: UserDefaults

    var debridReady: Bool { debridService != .none && !debridKey.trimmingCharacters(in: .whitespaces).isEmpty }

    init(sharesPrimaryAddons: Bool = false) {
        let d = ProfileScope.defaults
        store = d
        addonStore = sharesPrimaryAddons ? ProfileScope.defaults(for: 1) : d
        // Like Android TV, a fresh install comes with Cinemeta and OpenSubtitles as ordinary add-ons the user can remove.
        // Older installs showed Cinemeta's Popular rows without listing it, so it is added to their list once.
        var list = addonStore.stringArray(forKey: "addons") ?? [AddonClient.cinemeta, AddonClient.openSubtitles]
        if !addonStore.bool(forKey: "cinemetaListed") {
            if !list.contains(AddonClient.cinemeta) { list.insert(AddonClient.cinemeta, at: 0) }
            addonStore.set(true, forKey: "cinemetaListed")
        }
        addons = list
        streamMode = StreamMode(rawValue: d.string(forKey: "streamMode") ?? "") ?? .smart
        autoNext = d.object(forKey: "autoNext") as? Bool ?? true
        stillWatching = d.object(forKey: "stillWatching") as? Bool ?? false
        stillWatchingAfter = d.object(forKey: "stillWatchingAfter") as? Int ?? 3
        sameRelease = d.object(forKey: "sameRelease") as? Bool ?? true
        preloadNext = d.object(forKey: "preloadNext") as? Bool ?? true
        failoverEnabled = d.object(forKey: "failoverEnabled") as? Bool ?? true
        maxSwitches = d.object(forKey: "maxSwitches") as? Int ?? 6
        startupTimeout = d.object(forKey: "startupTimeout") as? Int ?? 20
        pinnedSources = d.stringArray(forKey: "pinnedSources") ?? []
        theme = MeowioTheme(rawValue: d.string(forKey: "theme") ?? "") ?? .meowio
        var unreadable: Set<String> = []
        // Playlists hold Xtream logins, so they are kept sealed like the API keys.
        if let json = d.secret(forKey: "liveSourcesSealed"), let data = json.data(using: .utf8),
           let list = try? JSONDecoder().decode([LiveSource].self, from: data) {
            liveSources = list
        } else if d.string(forKey: "liveSourcesSealed") != nil {
            unreadable.insert("liveSourcesSealed")
            liveSources = []
        } else if let data = d.data(forKey: "liveSources"), let list = try? JSONDecoder().decode([LiveSource].self, from: data) {
            liveSources = list
        } else if let data = d.data(forKey: "liveSource"), let s = try? JSONDecoder().decode(LiveSource.self, from: data) {
            liveSources = s.isEmpty ? [] : [s]
        } else if let legacy = d.string(forKey: "playlistURL"), !legacy.isEmpty {
            liveSources = [LiveSource(type: .m3u, url: legacy)]
        } else {
            liveSources = []
        }
        liveVpnEnabled = d.object(forKey: "liveVpnEnabled") as? Bool ?? false
        liveVpnProxy = Self.loadSecret("liveVpnProxySealed", from: d, unreadable: &unreadable) ?? d.string(forKey: "liveVpnProxy") ?? ""
        liveTabVisible = d.object(forKey: "liveTabVisible") as? Bool ?? true
        aiKey = Self.loadSecret("aiKey", from: d, unreadable: &unreadable) ?? ""
        aiModel = d.string(forKey: "aiModel") ?? ""
        tmdbKey = Self.loadSecret("tmdbKey", from: d, unreadable: &unreadable) ?? ""
        debridService = DebridService(rawValue: d.string(forKey: "debridService") ?? "") ?? .none
        debridKey = Self.loadSecret("debridKey", from: d, unreadable: &unreadable) ?? ""
        audioLanguage = d.string(forKey: "audioLanguage") ?? ""
        subtitleLanguage = d.string(forKey: "subtitleLanguage") ?? ""
        subtitlesOn = d.object(forKey: "subtitlesOn") as? Bool ?? false
        autoSubtitleSync = d.object(forKey: "autoSubtitleSync") as? Bool ?? false
        skipIntro = d.object(forKey: "skipIntro") as? Bool ?? true
        upNextCard = d.object(forKey: "upNextCard") as? Bool ?? true
        heroTrailers = d.object(forKey: "heroTrailers") as? Bool ?? true
        subtitleStyle = d.data(forKey: "subtitleStyle").flatMap { try? JSONDecoder().decode(SubtitleStyle.self, from: $0) } ?? SubtitleStyle()
        homeCatalogOrder = d.stringArray(forKey: "homeCatalogOrder") ?? []
        disabledHomeCatalogs = d.stringArray(forKey: "disabledHomeCatalogs") ?? []
        showHero = d.object(forKey: "showHero") as? Bool ?? true
        showContinueWatching = d.object(forKey: "showContinueWatching") as? Bool ?? true
        posterLabels = d.object(forKey: "posterLabels") as? Bool ?? true
        seasonPosters = d.object(forKey: "seasonPosters") as? Bool ?? false
        contentWarnings = d.object(forKey: "contentWarnings") as? Bool ?? true
        customPosterPattern = d.string(forKey: CustomPosterSource.key) ?? ""
        hideUnreleased = d.object(forKey: "hideUnreleased") as? Bool ?? false
        homeLayout = HomeLayout(rawValue: d.string(forKey: "homeLayout") ?? "") ?? .modern
        landscapePosters = d.object(forKey: "landscapePosters") as? Bool ?? false
        ambientMinutes = d.object(forKey: "ambientMinutes") as? Int ?? 0
        customAccent = d.string(forKey: "customAccent") ?? "#FF5C9E"
        customBackground = d.string(forKey: "customBackground") ?? "#120A14"
        unreadableSecrets = unreadable
    }

    /// The sealed value last written for each secret and the plain value it holds. Saving any
    /// setting used to re-encrypt all three keys; now a key is sealed again only when it changed.
    private var sealedSecrets: [String: (sealed: String, plain: String)] = [:]

    /// Secrets that are stored but could not be opened (a Keychain hiccup). They are never overwritten
    /// with an empty value, so the key is still there once the Keychain answers again.
    private var unreadableSecrets: Set<String> = []

    private static func loadSecret(_ key: String, from d: UserDefaults, unreadable: inout Set<String>) -> String? {
        let value = d.secret(forKey: key)
        if value == nil, let stored = d.string(forKey: key), !stored.isEmpty { unreadable.insert(key) }
        return value
    }

    private func saveSecret(_ value: String, forKey key: String) {
        if unreadableSecrets.contains(key) {
            if value.isEmpty { return }
            unreadableSecrets.remove(key)
        }
        if let last = sealedSecrets[key], last.plain == value, store.string(forKey: key) == last.sealed { return }
        store.setSecret(value, forKey: key)
        if let sealed = store.string(forKey: key) { sealedSecrets[key] = (sealed, value) }
    }

    private func save() {
        let d = store
        addonStore.set(addons, forKey: "addons")
        d.set(streamMode.rawValue, forKey: "streamMode")
        d.set(autoNext, forKey: "autoNext")
        d.set(stillWatching, forKey: "stillWatching")
        d.set(stillWatchingAfter, forKey: "stillWatchingAfter")
        d.set(sameRelease, forKey: "sameRelease")
        d.set(preloadNext, forKey: "preloadNext")
        d.set(failoverEnabled, forKey: "failoverEnabled")
        d.set(maxSwitches, forKey: "maxSwitches")
        d.set(startupTimeout, forKey: "startupTimeout")
        d.set(pinnedSources, forKey: "pinnedSources")
        d.set(theme.rawValue, forKey: "theme")
        if !(unreadableSecrets.contains("liveSourcesSealed") && liveSources.isEmpty),
           let data = try? JSONEncoder().encode(liveSources), let json = String(data: data, encoding: .utf8) {
            unreadableSecrets.remove("liveSourcesSealed")
            saveSecret(json, forKey: "liveSourcesSealed")
            for legacy in ["liveSources", "liveSource", "playlistURL"] where d.object(forKey: legacy) != nil {
                d.removeObject(forKey: legacy)
            }
        }
        d.set(liveVpnEnabled, forKey: "liveVpnEnabled")
        saveSecret(liveVpnProxy, forKey: "liveVpnProxySealed")
        if d.object(forKey: "liveVpnProxy") != nil { d.removeObject(forKey: "liveVpnProxy") }
        d.set(liveTabVisible, forKey: "liveTabVisible")
        saveSecret(aiKey, forKey: "aiKey")
        d.set(aiModel, forKey: "aiModel")
        saveSecret(tmdbKey, forKey: "tmdbKey")
        d.set(debridService.rawValue, forKey: "debridService")
        saveSecret(debridKey, forKey: "debridKey")
        d.set(audioLanguage, forKey: "audioLanguage")
        d.set(subtitleLanguage, forKey: "subtitleLanguage")
        d.set(subtitlesOn, forKey: "subtitlesOn")
        d.set(autoSubtitleSync, forKey: "autoSubtitleSync")
        d.set(skipIntro, forKey: "skipIntro")
        d.set(upNextCard, forKey: "upNextCard")
        d.set(heroTrailers, forKey: "heroTrailers")
        if let data = try? JSONEncoder().encode(subtitleStyle) { d.set(data, forKey: "subtitleStyle") }
        d.set(homeCatalogOrder, forKey: "homeCatalogOrder")
        d.set(disabledHomeCatalogs, forKey: "disabledHomeCatalogs")
        d.set(showHero, forKey: "showHero")
        d.set(showContinueWatching, forKey: "showContinueWatching")
        d.set(posterLabels, forKey: "posterLabels")
        d.set(seasonPosters, forKey: "seasonPosters")
        d.set(contentWarnings, forKey: "contentWarnings")
        d.set(customPosterPattern, forKey: CustomPosterSource.key)
        d.set(hideUnreleased, forKey: "hideUnreleased")
        d.set(homeLayout.rawValue, forKey: "homeLayout")
        d.set(landscapePosters, forKey: "landscapePosters")
        d.set(ambientMinutes, forKey: "ambientMinutes")
        d.set(customAccent, forKey: "customAccent")
        d.set(customBackground, forKey: "customBackground")
    }

    /// Hide Unreleased Content: titles whose year is still to come.
    func visible(_ items: [MetaItem]) -> [MetaItem] {
        guard hideUnreleased else { return items }
        let year = Calendar.current.component(.year, from: Date())
        return items.filter { item in
            guard let info = item.releaseInfo, let y = Int(info.prefix(4)) else { return true }
            return y <= year
        }
    }

    /// Home catalogs in the user's order: saved keys first, then any new catalog in add-on order.
    func orderedHomeCatalogs(_ catalogs: [AddonClient.AddonCatalog]) -> [AddonClient.AddonCatalog] {
        guard !homeCatalogOrder.isEmpty else { return catalogs }
        let rank = Dictionary(homeCatalogOrder.enumerated().map { ($1, $0) }, uniquingKeysWith: { a, _ in a })
        return catalogs.enumerated().sorted { a, b in
            switch (rank[a.element.rowId], rank[b.element.rowId]) {
            case let (x?, y?): return x < y
            case (_?, nil): return true
            case (nil, _?): return false
            case (nil, nil): return a.offset < b.offset
            }
        }.map(\.element)
    }

    func addAddon(_ raw: String) {
        var s = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if s.hasPrefix("stremio://") { s = "https://" + s.dropFirst("stremio://".count) }
        if s.hasSuffix("/manifest.json") { s = String(s.dropLast("/manifest.json".count)) }
        while s.hasSuffix("/") { s.removeLast() }
        guard !s.isEmpty, URL(string: s) != nil, !addons.contains(s) else { return }
        addons.append(s)
    }

    /// The proxy Live TV playback should use now, or "" when the Live TV VPN is off or not set up.
    var liveProxyForPlayback: String {
        guard liveVpnEnabled, let proxy = LiveVpnGuard.parseProxy(liveVpnProxy) else { return "" }
        return proxy.asUrl()
    }

    func togglePinned(_ name: String) {
        if let i = pinnedSources.firstIndex(of: name) { pinnedSources.remove(at: i) } else { pinnedSources.append(name) }
    }

    // MARK: Backup and restore

    /// Settings backup. The AI key and debrid key are left out on purpose so a backup is safe to share.
    struct Backup: Codable {
        var app = "meowio-tvos"
        var version = 1
        var addons: [String]
        var streamMode: StreamMode
        var autoNext: Bool
        var sameRelease: Bool
        var preloadNext: Bool
        var failoverEnabled: Bool
        var maxSwitches: Int
        var startupTimeout: Int
        var pinnedSources: [String]
        var theme: MeowioTheme
        /// Older backups hold one playlist here; newer ones use liveSources.
        var liveSource: LiveSource?
        var liveTabVisible: Bool
        /// True when personal add-on links were left out; restoring keeps this device's own. Absent in older backups.
        var privateAddonLinksLeftOut: Bool?
        var audioLanguage: String?
        var subtitleLanguage: String?
        var subtitlesOn: Bool?
        var skipIntro: Bool?
        var upNextCard: Bool?
        var debridService: DebridService?
        var liveSources: [LiveSource]?
        var liveVpnEnabled: Bool?
    }

    /// True for an add-on link that carries anything beyond a host and /manifest.json (usually a debrid key).
    static func isPrivateAddonLink(_ link: String) -> Bool {
        guard let c = URLComponents(string: link.trimmingCharacters(in: .whitespaces)),
              let host = c.host, !host.isEmpty else { return true }
        if c.user != nil || c.password != nil || c.query != nil || c.fragment != nil { return true }
        var path = c.path
        while path.hasSuffix("/") { path.removeLast() }
        if path.lowercased().hasSuffix("/manifest.json") { path.removeLast("/manifest.json".count) }
        return !path.trimmingCharacters(in: CharacterSet(charactersIn: "/")).isEmpty
    }

    /// A Live TV source that carries a login: an Xtream account, or a playlist address with a user,
    /// password or query (providers put the account in the query).
    static func isPrivateLiveSource(_ source: LiveSource) -> Bool {
        if !source.username.isEmpty || !source.password.isEmpty { return true }
        guard let c = URLComponents(string: source.url.trimmingCharacters(in: .whitespaces)) else { return true }
        return c.user != nil || c.password != nil || c.query != nil
    }

    func exportBackup(includePrivateAddonLinks: Bool = false) -> String {
        let backedUpAddons = includePrivateAddonLinks ? addons : addons.filter { !Self.isPrivateAddonLink($0) }
        var b = Backup(addons: backedUpAddons, streamMode: streamMode, autoNext: autoNext, sameRelease: sameRelease,
                       preloadNext: preloadNext, failoverEnabled: failoverEnabled, maxSwitches: maxSwitches,
                       startupTimeout: startupTimeout, pinnedSources: pinnedSources, theme: theme,
                       liveSource: nil, liveTabVisible: liveTabVisible)
        // Xtream logins and playlist addresses with a login in them are private, like add-on links.
        b.liveSources = includePrivateAddonLinks ? liveSources : liveSources.filter { !Self.isPrivateLiveSource($0) }
        // The proxy address can hold a login, so only the on/off choice is backed up.
        b.liveVpnEnabled = liveVpnEnabled
        if !includePrivateAddonLinks { b.privateAddonLinksLeftOut = true }
        b.audioLanguage = audioLanguage
        b.subtitleLanguage = subtitleLanguage
        b.subtitlesOn = subtitlesOn
        b.skipIntro = skipIntro
        b.upNextCard = upNextCard
        // The debrid service is kept, its key is not, so a backup is safe to share.
        b.debridService = debridService
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        guard let data = try? encoder.encode(b), let text = String(data: data, encoding: .utf8) else { return "" }
        return text
    }

    @discardableResult
    func restoreBackup(_ text: String) -> Bool {
        guard let data = text.data(using: .utf8), let b = try? JSONDecoder().decode(Backup.self, from: data),
              b.app.hasPrefix("meowio") else { return false }
        if b.privateAddonLinksLeftOut == true {
            let kept = addons.filter { Self.isPrivateAddonLink($0) && !b.addons.contains($0) }
            addons = b.addons + kept
        } else {
            addons = b.addons
        }
        streamMode = b.streamMode
        autoNext = b.autoNext
        sameRelease = b.sameRelease
        preloadNext = b.preloadNext
        failoverEnabled = b.failoverEnabled
        maxSwitches = b.maxSwitches
        startupTimeout = b.startupTimeout
        pinnedSources = b.pinnedSources
        theme = b.theme
        if let list = b.liveSources {
            if b.privateAddonLinksLeftOut == true {
                // A shareable backup left the private playlists out: keep this TV's own.
                let kept = liveSources.filter { Self.isPrivateLiveSource($0) && !list.contains($0) }
                liveSources = list + kept
            } else {
                liveSources = list
            }
        }
        else if let one = b.liveSource { liveSources = one.isEmpty ? [] : [one] }
        if let v = b.liveVpnEnabled { liveVpnEnabled = v }
        liveTabVisible = b.liveTabVisible
        if let v = b.audioLanguage { audioLanguage = v }
        if let v = b.subtitleLanguage { subtitleLanguage = v }
        if let v = b.subtitlesOn { subtitlesOn = v }
        if let v = b.skipIntro { skipIntro = v }
        if let v = b.upNextCard { upNextCard = v }
        // A key belongs to one service: a restore that switches service must not keep the old key under the new one,
        // or the next credential sync would push it over the account's real key for that service.
        if let v = b.debridService, v != debridService { debridService = v; debridKey = "" }
        return true
    }
}

/// Glass panels: translucent material with a thin light rim, like the Android apps.
struct GlassBackground: ViewModifier {
    var radius: CGFloat = 20
    func body(content: Content) -> some View {
        content
            .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: radius))
            // Soft highlight along the top, like light catching the glass.
            .overlay(
                RoundedRectangle(cornerRadius: radius)
                    .fill(LinearGradient(colors: [Color.white.opacity(0.11), Color.clear], startPoint: .top, endPoint: .center))
                    .allowsHitTesting(false)
            )
            // Rim lit from the top left with a faint catch light on the opposite corner.
            .overlay(
                RoundedRectangle(cornerRadius: radius)
                    .strokeBorder(
                        LinearGradient(
                            colors: [Color.white.opacity(0.38), Color.white.opacity(0.08), Color.white.opacity(0.16)],
                            startPoint: .topLeading, endPoint: .bottomTrailing),
                        lineWidth: 1)
            )
    }
}

extension View {
    func glass(radius: CGFloat = 20) -> some View { modifier(GlassBackground(radius: radius)) }
}
