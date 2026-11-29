import SwiftUI

/// Small shared helpers for the Simkl and MDBList stores.
enum TrackingHTTP {
    struct Reply { var status: Int; var json: Any? }

    static func send(_ url: URL, method: String = "GET", headers: [String: String] = [:], body: Any? = nil) async -> Reply {
        var r = URLRequest(url: url)
        r.httpMethod = method
        r.timeoutInterval = 20
        r.setValue("application/json", forHTTPHeaderField: "Content-Type")
        r.setValue("Meowio", forHTTPHeaderField: "User-Agent")
        for (k, v) in headers { r.setValue(v, forHTTPHeaderField: k) }
        if let body { r.httpBody = try? JSONSerialization.data(withJSONObject: body) }
        guard let result = try? await URLSession.shared.data(for: r) else { return Reply(status: 0, json: nil) }
        let status = (result.1 as? HTTPURLResponse)?.statusCode ?? 0
        return Reply(status: status, json: try? JSONSerialization.jsonObject(with: result.0))
    }

    static func iso(_ s: Any?) -> Date {
        guard let s = s as? String else { return Date() }
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return f.date(from: s) ?? ISO8601DateFormatter().date(from: s) ?? Date()
    }

    /// Body that names a movie or an episode by IMDb id, or nil for titles that can't be matched.
    static func item(meta: MetaItem, videoId: String?) -> [String: Any]? {
        if meta.type == "movie", meta.id.hasPrefix("tt") {
            return ["movie": ["ids": ["imdb": meta.id]]]
        }
        if meta.type == "series", let ref = EpisodeRef(videoId), ref.showId.hasPrefix("tt") {
            return ["show": ["ids": ["imdb": ref.showId]], "episode": ["season": ref.season, "number": ref.episode]]
        }
        return nil
    }

    /// Body for the history endpoints (movies / shows with seasons) shared by Simkl and MDBList.
    static func historyBody(_ item: [String: Any], watched: Bool) -> [String: Any] {
        var body: [String: Any] = [:]
        if let movie = item["movie"] as? [String: Any] {
            var m = movie
            if watched { m["watched_at"] = ISO8601DateFormatter().string(from: Date()) }
            body["movies"] = [m] as [[String: Any]]
        } else if let show = item["show"] as? [String: Any], let ep = item["episode"] as? [String: Any] {
            var s = show
            let episodes: [[String: Any]] = [["number": ep["number"] ?? 0]]
            s["seasons"] = [["number": ep["season"] ?? 0, "episodes": episodes]] as [[String: Any]]
            body["shows"] = [s] as [[String: Any]]
        }
        return body
    }

    static func meta(imdb: String, type: String, title: String, year: Any?) -> MetaItem {
        var m = MetaItem(id: imdb, type: type, name: title)
        m.poster = "https://images.metahub.space/poster/medium/\(imdb)/img"
        m.background = "https://images.metahub.space/background/medium/\(imdb)/img"
        if let y = year as? Int { m.releaseInfo = String(y) }
        return m
    }
}

// MARK: - Simkl

/// Simkl for one profile: PIN sign-in (enter a code on simkl.com/pin), scrobbling, watched marks, plan to watch list
/// and watched history, like the Android TV app.
@MainActor
final class SimklStore: ObservableObject {
    struct Pin: Equatable {
        var userCode: String
        var verificationURL: String
        var expires: Date
        var interval: Int
    }

    @Published private(set) var username: String?
    @Published private(set) var pending: Pin?
    @Published private(set) var watchlist: [MetaItem] = []
    @Published private(set) var syncing = false
    @Published var message: String?

    private let store = ProfileScope.defaults
    private var accessToken: String?
    private var pollTask: Task<Void, Never>?
    private var lastScrobble: (key: String, action: String, at: Date)?

    static let api = "https://api.simkl.com"

    init() {
        accessToken = store.secret(forKey: "simklAccess")
        username = store.string(forKey: "simklUser")
    }

    static var clientId: String {
        let own = UserDefaults.standard.string(forKey: "simklClientId")?.trimmingCharacters(in: .whitespaces) ?? ""
        return own.isEmpty ? BuildSecrets.simklClientId : own
    }
    static var hasBuiltInApp: Bool { !BuildSecrets.simklClientId.isEmpty }
    static var configured: Bool { !clientId.isEmpty }
    var connected: Bool { accessToken != nil }

    // MARK: Sign-in

    func startSignIn() async {
        guard Self.configured else { message = "Simkl isn't set up yet."; return }
        message = nil
        let cid = Self.clientId
        guard let url = URL(string: "\(Self.api)/oauth/pin?client_id=\(cid)&app-name=meowio&app-version=1"),
              let obj = await TrackingHTTP.send(url).json as? [String: Any],
              let user = obj["user_code"] as? String else {
            message = "Could not reach Simkl. Check the client ID."
            return
        }
        let pin = Pin(userCode: user, verificationURL: obj["verification_url"] as? String ?? "https://simkl.com/pin",
                      expires: Date().addingTimeInterval(Double(obj["expires_in"] as? Int ?? 900)),
                      interval: max(obj["interval"] as? Int ?? 5, 3))
        pending = pin
        pollTask?.cancel()
        pollTask = Task { await poll(pin) }
    }

    func cancelSignIn() {
        pollTask?.cancel()
        pending = nil
    }

    private func poll(_ pin: Pin) async {
        while !Task.isCancelled, Date() < pin.expires {
            try? await Task.sleep(nanoseconds: UInt64(pin.interval) * 1_000_000_000)
            if Task.isCancelled { return }
            guard let url = URL(string: "\(Self.api)/oauth/pin/\(pin.userCode)?client_id=\(Self.clientId)") else { return }
            if let obj = await TrackingHTTP.send(url).json as? [String: Any],
               let token = obj["access_token"] as? String, !token.isEmpty {
                accessToken = token
                store.setSecret(token, forKey: "simklAccess")
                pending = nil
                await loadUser()
                await sync()
                return
            }
        }
        if !Task.isCancelled { message = "The code expired. Try again." }
        pending = nil
    }

    func signOut() {
        accessToken = nil
        username = nil
        watchlist = []
        for k in ["simklAccess", "simklUser"] { store.removeObject(forKey: k) }
    }

    private func loadUser() async {
        let r = await request("/users/settings", method: "POST", body: [:])
        if let obj = r.json as? [String: Any], let user = obj["user"] as? [String: Any] {
            username = user["name"] as? String
            store.set(username, forKey: "simklUser")
        }
    }

    // MARK: HTTP

    private func request(_ path: String, method: String = "GET", body: Any? = nil) async -> TrackingHTTP.Reply {
        let sep = path.contains("?") ? "&" : "?"
        guard let url = URL(string: "\(Self.api)\(path)\(sep)client_id=\(Self.clientId)&app-name=meowio&app-version=1") else {
            return .init(status: 0, json: nil)
        }
        var headers = ["simkl-api-key": Self.clientId]
        if let accessToken { headers["Authorization"] = "Bearer \(accessToken)" }
        let r = await TrackingHTTP.send(url, method: method, headers: headers, body: body)
        if r.status == 401 { signOut(); message = "Simkl signed out. Sign in again." }
        return r
    }

    // MARK: Scrobbling and marks

    func scrobble(_ action: String, meta: MetaItem, videoId: String?, progress: Double) {
        guard connected, var body = TrackingHTTP.item(meta: meta, videoId: videoId) else { return }
        let key = videoId ?? meta.id
        if let last = lastScrobble, last.key == key, last.action == action, Date().timeIntervalSince(last.at) < 5 { return }
        lastScrobble = (key, action, Date())
        body["progress"] = (progress * 100).rounded() / 100
        Task { _ = await request("/scrobble/\(action)", method: "POST", body: body) }
    }

    func setWatched(_ watched: Bool, meta: MetaItem, videoId: String?) {
        guard connected, let item = TrackingHTTP.item(meta: meta, videoId: videoId) else { return }
        let body = TrackingHTTP.historyBody(item, watched: watched)
        Task { _ = await request(watched ? "/sync/history" : "/sync/history/remove", method: "POST", body: body) }
    }

    /// Removes a whole title (every episode of a show) from Simkl history.
    func removeTitleFromHistory(meta: MetaItem) {
        guard connected, meta.id.hasPrefix("tt") else { return }
        let entry: [String: Any] = ["ids": ["imdb": meta.id]]
        let body: [String: Any] = meta.type == "movie" ? ["movies": [entry]] : ["shows": [entry]]
        Task { _ = await request("/sync/history/remove", method: "POST", body: body) }
    }

    /// Adding puts the title on Plan to watch. Simkl has no plain remove, so removal stays local.
    func setInWatchlist(_ add: Bool, meta: MetaItem) {
        guard meta.id.hasPrefix("tt"), meta.type == "movie" || meta.type == "series" else { return }
        if add {
            if !watchlist.contains(where: { $0.id == meta.id }) { watchlist.insert(meta, at: 0) }
        } else {
            watchlist.removeAll { $0.id == meta.id }
        }
        guard connected, add else { return }
        let entry: [String: Any] = ["to": "plantowatch", "ids": ["imdb": meta.id]]
        let body: [String: Any] = meta.type == "movie" ? ["movies": [entry]] : ["shows": [entry]]
        Task { _ = await request("/sync/add-to-list", method: "POST", body: body) }
    }

    // MARK: Sync

    func sync(into library: LibraryStore? = nil) async {
        guard connected, !syncing else { return }
        syncing = true
        defer { syncing = false }
        if username == nil { await loadUser() }

        var list: [MetaItem] = []
        for (kind, type, key) in [("movies", "movie", "movie"), ("shows", "series", "show")] {
            guard let obj = await request("/sync/all-items/\(kind)/plantowatch").json as? [String: Any],
                  let items = obj[kind] as? [[String: Any]] else { continue }
            for it in items {
                guard let m = it[key] as? [String: Any], let ids = m["ids"] as? [String: Any],
                      let imdb = ids["imdb"] as? String, imdb.hasPrefix("tt") else { continue }
                list.append(TrackingHTTP.meta(imdb: imdb, type: type, title: m["title"] as? String ?? imdb, year: m["year"]))
            }
        }
        watchlist = list
        guard let library else { return }
        library.mergeSaved(list, source: "simkl")

        if let obj = await request("/sync/all-items/movies/completed").json as? [String: Any],
           let items = obj["movies"] as? [[String: Any]] {
            for it in items {
                guard let m = it["movie"] as? [String: Any], let ids = m["ids"] as? [String: Any],
                      let imdb = ids["imdb"] as? String, imdb.hasPrefix("tt") else { continue }
                let meta = TrackingHTTP.meta(imdb: imdb, type: "movie", title: m["title"] as? String ?? imdb, year: m["year"])
                library.markWatched(meta: meta, videoId: nil, notify: false, at: TrackingHTTP.iso(it["last_watched_at"]))
            }
        }
        if let obj = await request("/sync/all-items/shows?episode_watched_at=yes").json as? [String: Any],
           let items = obj["shows"] as? [[String: Any]] {
            for it in items.prefix(300) {
                guard let s = it["show"] as? [String: Any], let ids = s["ids"] as? [String: Any],
                      let imdb = ids["imdb"] as? String, imdb.hasPrefix("tt") else { continue }
                let meta = TrackingHTTP.meta(imdb: imdb, type: "series", title: s["title"] as? String ?? imdb, year: s["year"])
                for season in it["seasons"] as? [[String: Any]] ?? [] {
                    guard let sn = season["number"] as? Int, sn > 0 else { continue }
                    for ep in season["episodes"] as? [[String: Any]] ?? [] {
                        guard let en = ep["number"] as? Int else { continue }
                        library.markWatched(meta: meta, videoId: "\(imdb):\(sn):\(en)", notify: false,
                                            at: TrackingHTTP.iso(ep["watched_at"]))
                    }
                }
            }
        }
    }
}

struct SimklSettingsView: View {
    @EnvironmentObject var simkl: SimklStore
    @EnvironmentObject var library: LibraryStore
    @AppStorage("simklClientId") private var ownClientId = ""
    var body: some View {
        List {
            if simkl.connected {
                Section {
                    Text("Signed in as \(simkl.username ?? "Simkl user")")
                    Button(simkl.syncing ? "Syncing…" : "Sync now") { Task { await simkl.sync(into: library) } }
                        .disabled(simkl.syncing)
                    Button("Sign out", role: .destructive) { simkl.signOut() }
                } footer: {
                    Text("What you watch is scrobbled to Simkl, your watched history and Plan to watch list come back here, and titles you add to My List go to Plan to watch.")
                }
            } else if let pin = simkl.pending {
                Section {
                    VStack(alignment: .leading, spacing: 20) {
                        Text("On your phone or computer, go to").foregroundStyle(.secondary)
                        Text(pin.verificationURL).font(.title2.bold())
                        Text("and enter this code:").foregroundStyle(.secondary)
                        Text(pin.userCode).font(.system(size: 72, weight: .heavy, design: .monospaced)).kerning(8)
                        HStack(spacing: 14) { ProgressView(); Text("Waiting for Simkl…") }
                    }
                    .padding(.vertical, 20)
                    Button("Cancel") { simkl.cancelSignIn() }
                }
            } else {
                Section {
                    Button("Sign in to Simkl") { Task { await simkl.startSignIn() } }
                        .disabled(!SimklStore.configured)
                    if !SimklStore.hasBuiltInApp {
                        TextField("Your Simkl app client ID", text: $ownClientId)
                    }
                } footer: {
                    Text(SimklStore.configured ? "You'll get a short code to enter at simkl.com/pin."
                         : "This build has no Simkl app. Create one at simkl.com/settings/developer and paste its client ID.")
                }
            }
            if let m = simkl.message { Text(m).foregroundStyle(.secondary) }
        }
        .meowioPageTitle("Simkl")
    }
}

// MARK: - MDBList

/// MDBList for one profile: code sign-in with the build's MDBList app (like the other Meowio apps), watchlist,
/// watched history and scrobbling. Older installs that saved a personal API key keep working with it.
@MainActor
final class MDBListStore: ObservableObject {
    struct DeviceCode: Equatable {
        var deviceCode: String
        var userCode: String
        var verificationURL: String
        var expires: Date
        var interval: Int
    }

    @Published private(set) var username: String?
    @Published private(set) var pending: DeviceCode?
    @Published private(set) var watchlist: [MetaItem] = []
    @Published private(set) var syncing = false
    @Published var message: String?

    private let store = ProfileScope.defaults
    private var apiKey: String?
    private var accessToken: String?
    private var refreshToken: String?
    private var expiresAt: Date?
    private var pollTask: Task<Void, Never>?
    private var lastScrobble: (key: String, action: String, at: Date)?

    static let api = "https://api.mdblist.com"
    static var clientId: String { BuildSecrets.mdblistClientId }
    static var configured: Bool { !clientId.isEmpty }

    init() {
        apiKey = store.secret(forKey: "mdblistKey")
        accessToken = store.secret(forKey: "mdblistAccess")
        refreshToken = store.secret(forKey: "mdblistRefresh")
        if let t = store.object(forKey: "mdblistExpires") as? Double { expiresAt = Date(timeIntervalSince1970: t) }
        username = store.string(forKey: "mdblistUser")
    }

    var connected: Bool { accessToken != nil || apiKey != nil }

    // MARK: Sign-in

    func startSignIn() async {
        guard Self.configured else { message = "MDBList isn't set up yet."; return }
        message = nil
        let r = await oauth("/oauth/device-authorization/", ["scope": "write"])
        guard r.status == 200, let obj = r.json as? [String: Any],
              let device = obj["device_code"] as? String, let user = obj["user_code"] as? String else {
            message = "Could not reach MDBList."
            return
        }
        let code = DeviceCode(deviceCode: device, userCode: user,
                              verificationURL: obj["verification_uri"] as? String ?? "https://mdblist.com/oauth/device/",
                              expires: Date().addingTimeInterval(Double(obj["expires_in"] as? Int ?? 600)),
                              interval: max(obj["interval"] as? Int ?? 5, 2))
        pending = code
        pollTask?.cancel()
        pollTask = Task { await poll(code) }
    }

    func cancelSignIn() {
        pollTask?.cancel()
        pending = nil
    }

    private func poll(_ code: DeviceCode) async {
        var wait = code.interval
        while !Task.isCancelled, Date() < code.expires {
            try? await Task.sleep(nanoseconds: UInt64(wait) * 1_000_000_000)
            if Task.isCancelled { return }
            let r = await oauth("/oauth/token/", ["grant_type": "urn:ietf:params:oauth:grant-type:device_code",
                                                  "device_code": code.deviceCode, "scope": "write"])
            if r.status == 200, let obj = r.json as? [String: Any], obj["access_token"] is String {
                saveTokens(obj)
                pending = nil
                await loadUser()
                await sync()
                return
            }
            let error = (r.json as? [String: Any])?["error"] as? String
            if error == "slow_down" { wait += 5 }
            if error == "expired_token" { break }
            if error == "access_denied" {
                pending = nil
                message = "Sign-in was declined on MDBList."
                return
            }
        }
        if !Task.isCancelled { message = "The code expired. Try again." }
        pending = nil
    }

    /// Uses the MDBList API key saved on the Nuvio account (from the phone or Android TV) while not signed in here.
    func useAccountKey(_ key: String) async {
        guard accessToken == nil, !key.isEmpty, key != apiKey, SecretBox.fingerprint(key) != declinedKeyFingerprint() else { return }
        apiKey = key
        store.setSecret(key, forKey: "mdblistKey")
        await loadUser()
    }

    /// Only a fingerprint of the declined key is kept. Older versions kept the key itself: that is
    /// replaced with its fingerprint the first time it is read.
    private func declinedKeyFingerprint() -> String? {
        guard let stored = store.string(forKey: "mdblistDeclinedKey") else { return nil }
        if SecretBox.isFingerprint(stored) { return stored }
        let fingerprint = SecretBox.fingerprint(stored)
        store.set(fingerprint, forKey: "mdblistDeclinedKey")
        return fingerprint
    }

    func signOut() {
        if let token = refreshToken {
            Task { _ = await oauth("/oauth/revoke_token/", ["token": token, "token_type_hint": "refresh_token"]) }
        }
        // Signing out here keeps the account's key from coming straight back on the next sync.
        if let apiKey { store.set(SecretBox.fingerprint(apiKey), forKey: "mdblistDeclinedKey") }
        apiKey = nil
        accessToken = nil
        refreshToken = nil
        expiresAt = nil
        username = nil
        watchlist = []
        for k in ["mdblistKey", "mdblistAccess", "mdblistRefresh", "mdblistExpires", "mdblistUser"] { store.removeObject(forKey: k) }
    }

    private func saveTokens(_ obj: [String: Any]) {
        accessToken = obj["access_token"] as? String
        refreshToken = obj["refresh_token"] as? String ?? refreshToken
        expiresAt = Date().addingTimeInterval(obj["expires_in"] as? Double ?? 3600)
        store.setSecret(accessToken, forKey: "mdblistAccess")
        store.setSecret(refreshToken, forKey: "mdblistRefresh")
        store.set(expiresAt?.timeIntervalSince1970, forKey: "mdblistExpires")
    }

    private func refreshIfNeeded() async {
        guard let refreshToken, let expiresAt, expiresAt.timeIntervalSinceNow < 60 else { return }
        let r = await oauth("/oauth/token/", ["grant_type": "refresh_token", "refresh_token": refreshToken])
        if r.status == 200, let obj = r.json as? [String: Any], obj["access_token"] is String { saveTokens(obj) }
        else if r.status == 400 || r.status == 401 { signOut(); message = "MDBList signed out. Sign in again." }
    }

    private func loadUser() async {
        if let obj = await get("/user").json as? [String: Any] {
            username = obj["username"] as? String ?? obj["name"] as? String
            store.set(username, forKey: "mdblistUser")
        }
    }

    /// Form-encoded OAuth request with the build's client ID.
    private func oauth(_ path: String, _ fields: [String: String]) async -> TrackingHTTP.Reply {
        guard let url = URL(string: Self.api + path) else { return .init(status: 0, json: nil) }
        var r = URLRequest(url: url)
        r.httpMethod = "POST"
        r.timeoutInterval = 20
        r.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        r.setValue("Meowio", forHTTPHeaderField: "User-Agent")
        var form = URLComponents()
        form.queryItems = fields.merging(["client_id": Self.clientId]) { a, _ in a }.map { URLQueryItem(name: $0.key, value: $0.value) }
        r.httpBody = form.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B").data(using: .utf8)
        guard let result = try? await URLSession.shared.data(for: r) else { return .init(status: 0, json: nil) }
        return .init(status: (result.1 as? HTTPURLResponse)?.statusCode ?? 0, json: try? JSONSerialization.jsonObject(with: result.0))
    }

    // MARK: API

    private func get(_ path: String) async -> TrackingHTTP.Reply {
        await send(path, method: "GET", body: nil)
    }

    private func post(_ path: String, _ body: Any) async -> TrackingHTTP.Reply {
        await send(path, method: "POST", body: body)
    }

    /// Signed-in users send their token; installs that saved a personal API key send that instead.
    private func send(_ path: String, method: String, body: Any?) async -> TrackingHTTP.Reply {
        await refreshIfNeeded()
        if let token = accessToken, let u = URL(string: Self.api + path) {
            return await TrackingHTTP.send(u, method: method, headers: ["Authorization": "Bearer \(token)"], body: body)
        }
        let sep = path.contains("?") ? "&" : "?"
        guard let k = apiKey, let u = URL(string: "\(Self.api)\(path)\(sep)apikey=\(k)") else { return .init(status: 0, json: nil) }
        return await TrackingHTTP.send(u, method: method, body: body)
    }

    func scrobble(_ action: String, meta: MetaItem, videoId: String?, progress: Double) {
        guard connected, var body = TrackingHTTP.item(meta: meta, videoId: videoId) else { return }
        let key = videoId ?? meta.id
        if let last = lastScrobble, last.key == key, last.action == action, Date().timeIntervalSince(last.at) < 5 { return }
        lastScrobble = (key, action, Date())
        body["progress"] = (progress * 100).rounded() / 100
        Task { _ = await post("/scrobble/\(action)", body) }
    }

    func setWatched(_ watched: Bool, meta: MetaItem, videoId: String?) {
        guard connected, let item = TrackingHTTP.item(meta: meta, videoId: videoId) else { return }
        let body = TrackingHTTP.historyBody(item, watched: watched)
        Task { _ = await post(watched ? "/sync/watched" : "/sync/watched/remove", body) }
    }

    /// Removes a whole title (every episode of a show) from MDBList watched history.
    func removeTitleFromHistory(meta: MetaItem) {
        guard connected, meta.id.hasPrefix("tt") else { return }
        let entry: [String: Any] = ["ids": ["imdb": meta.id]]
        let body: [String: Any] = meta.type == "movie" ? ["movies": [entry]] : ["shows": [entry]]
        Task { _ = await post("/sync/watched/remove", body) }
    }

    func setInWatchlist(_ add: Bool, meta: MetaItem) {
        guard connected, meta.id.hasPrefix("tt"), meta.type == "movie" || meta.type == "series" else { return }
        let entry: [String: Any] = ["imdb": meta.id]
        let body: [String: Any] = meta.type == "movie" ? ["movies": [entry]] : ["shows": [entry]]
        if add {
            if !watchlist.contains(where: { $0.id == meta.id }) { watchlist.insert(meta, at: 0) }
        } else {
            watchlist.removeAll { $0.id == meta.id }
        }
        Task { _ = await post(add ? "/watchlist/items/add" : "/watchlist/items/remove", body) }
    }

    private static func metas(_ obj: Any?) -> [MetaItem] {
        var rows: [[String: Any]] = []
        if let o = obj as? [String: Any] {
            rows = (o["movies"] as? [[String: Any]] ?? []).map { var r = $0; r["mediatype"] = "movie"; return r }
                 + (o["shows"] as? [[String: Any]] ?? []).map { var r = $0; r["mediatype"] = "show"; return r }
        } else if let a = obj as? [[String: Any]] { rows = a }
        return rows.compactMap { r in
            let imdb = (r["imdb_id"] as? String) ?? ((r["ids"] as? [String: Any])?["imdb"] as? String) ?? ""
            guard imdb.hasPrefix("tt") else { return nil }
            let kind = (r["mediatype"] as? String) ?? (r["type"] as? String) ?? "movie"
            return TrackingHTTP.meta(imdb: imdb, type: kind == "show" || kind == "series" ? "series" : "movie",
                                     title: r["title"] as? String ?? imdb, year: r["release_year"] ?? r["year"])
        }
    }

    func sync(into library: LibraryStore? = nil) async {
        guard connected, !syncing else { return }
        syncing = true
        defer { syncing = false }
        let list = Self.metas(await get("/watchlist/items?limit=200").json)
        watchlist = list
        guard let library else { return }
        library.mergeSaved(list, source: "mdblist")
        if let obj = await get("/sync/watched").json as? [String: Any] {
            for it in obj["movies"] as? [[String: Any]] ?? [] {
                let m = it["movie"] as? [String: Any] ?? it
                guard let ids = m["ids"] as? [String: Any], let imdb = ids["imdb"] as? String, imdb.hasPrefix("tt") else { continue }
                let meta = TrackingHTTP.meta(imdb: imdb, type: "movie", title: m["title"] as? String ?? imdb, year: m["year"])
                library.markWatched(meta: meta, videoId: nil, notify: false, at: TrackingHTTP.iso(it["last_watched_at"]))
            }
            for it in (obj["shows"] as? [[String: Any]] ?? []).prefix(300) {
                let s = it["show"] as? [String: Any] ?? it
                guard let ids = s["ids"] as? [String: Any], let imdb = ids["imdb"] as? String, imdb.hasPrefix("tt") else { continue }
                let meta = TrackingHTTP.meta(imdb: imdb, type: "series", title: s["title"] as? String ?? imdb, year: s["year"])
                for season in it["seasons"] as? [[String: Any]] ?? [] {
                    guard let sn = season["number"] as? Int, sn > 0 else { continue }
                    for ep in season["episodes"] as? [[String: Any]] ?? [] {
                        guard let en = ep["number"] as? Int else { continue }
                        library.markWatched(meta: meta, videoId: "\(imdb):\(sn):\(en)", notify: false,
                                            at: TrackingHTTP.iso(ep["last_watched_at"] ?? ep["watched_at"]))
                    }
                }
            }
        }
    }
}

struct MDBListSettingsView: View {
    @EnvironmentObject var mdb: MDBListStore
    @EnvironmentObject var library: LibraryStore
    var body: some View {
        List {
            if mdb.connected {
                Section {
                    Text("Connected as \(mdb.username ?? "MDBList user")")
                    Button(mdb.syncing ? "Syncing…" : "Sync now") { Task { await mdb.sync(into: library) } }
                        .disabled(mdb.syncing)
                    Button("Disconnect", role: .destructive) { mdb.signOut() }
                } footer: {
                    Text("What you watch is scrobbled to MDBList, your watched history and watchlist come back here, and My List follows your MDBList watchlist.")
                }
            } else if let code = mdb.pending {
                Section {
                    VStack(alignment: .leading, spacing: 20) {
                        Text("On your phone or computer, go to").foregroundStyle(.secondary)
                        Text(code.verificationURL).font(.title2.bold())
                        Text("and enter this code:").foregroundStyle(.secondary)
                        Text(code.userCode).font(.system(size: 72, weight: .heavy, design: .monospaced)).kerning(8)
                        HStack(spacing: 14) { ProgressView(); Text("Waiting for MDBList…") }
                    }
                    .padding(.vertical, 20)
                    Button("Cancel") { mdb.cancelSignIn() }
                }
            } else {
                Section {
                    Button("Sign in to MDBList") { Task { await mdb.startSignIn() } }
                        .disabled(!MDBListStore.configured)
                } footer: {
                    Text(MDBListStore.configured ? "You'll get a short code to enter on mdblist.com." : "Not set up yet.")
                }
            }
            if let m = mdb.message { Text(m).foregroundStyle(.secondary) }
        }
        .meowioPageTitle("MDBList")
    }
}
