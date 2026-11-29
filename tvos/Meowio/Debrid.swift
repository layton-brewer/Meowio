import Foundation

/// Turns torrent results into direct links through the user's debrid service, like Direct Debrid on the
/// Android TV app. Apple TV cannot run a torrent engine itself, so this is how torrent results play here.
enum Debrid {
    enum Failure: Error { case badKey, notCached, noFile, network }

    private static let videoExtensions: Set<String> = ["mkv", "mp4", "m4v", "avi", "mov", "webm", "ts", "m2ts", "wmv", "mpg", "mpeg"]

    /// A direct link for [stream], or throws. Uncached torrents fail fast so failover can move on.
    static func resolve(_ stream: StreamItem, season: Int?, episode: Int?, service: DebridService, key: String) async throws -> URL {
        guard let hash = stream.infoHash?.lowercased(), !hash.isEmpty else { throw Failure.noFile }
        let token = key.trimmingCharacters(in: .whitespacesAndNewlines)
        let magnet = "magnet:?xt=urn:btih:\(hash)"
        switch service {
        case .none: throw Failure.badKey
        case .realDebrid: return try await realDebrid(hash: hash, magnet: magnet, stream: stream, season: season, episode: episode, key: try await rdBearer(token))
        case .torbox: return try await torbox(hash: hash, magnet: magnet, stream: stream, season: season, episode: episode, key: token)
        case .premiumize: return try await premiumize(magnet: magnet, stream: stream, season: season, episode: episode, key: token)
        }
    }

    // MARK: Code sign-in (TorBox, Premiumize and Real-Debrid, like the Android TV app)

    struct DeviceCode: Equatable {
        var deviceCode: String
        var userCode: String
        var url: String
        var interval: Int
        var qrURL: String? = nil
    }

    static func canSignIn(_ service: DebridService) -> Bool {
        service == .torbox || service == .realDebrid || (service == .premiumize && !BuildSecrets.premiumizeClientId.isEmpty)
    }

    static func startSignIn(_ service: DebridService) async -> DeviceCode? {
        switch service {
        case .torbox:
            guard let (obj, _) = try? await send(get("\(tb)/user/auth/device/start?app=Meowio")),
                  let d = (obj as? [String: Any])?["data"] as? [String: Any],
                  let code = d["device_code"] as? String else { return nil }
            return DeviceCode(deviceCode: code, userCode: d["code"] as? String ?? "",
                              url: d["friendly_verification_url"] as? String ?? d["verification_url"] as? String ?? "https://tor.box/link",
                              interval: max(3, d["interval"] as? Int ?? 5), qrURL: d["verification_url_complete"] as? String)
        case .premiumize:
            guard let (obj, _) = try? await send(form("https://www.premiumize.me/token",
                                                      ["response_type": "device_code", "client_id": BuildSecrets.premiumizeClientId])),
                  let d = obj as? [String: Any], let code = d["device_code"] as? String else { return nil }
            return DeviceCode(deviceCode: code, userCode: d["user_code"] as? String ?? "",
                              url: d["verification_uri"] as? String ?? "https://www.premiumize.me/device",
                              interval: max(3, d["interval"] as? Int ?? 5), qrURL: d["verification_uri_complete"] as? String)
        case .realDebrid:
            guard let (obj, _) = try? await send(get("\(rdOAuth)/device/code?client_id=\(rdClientId)&new_credentials=yes")),
                  let d = obj as? [String: Any], let code = d["device_code"] as? String else { return nil }
            return DeviceCode(deviceCode: code, userCode: d["user_code"] as? String ?? "",
                              url: d["verification_url"] as? String ?? "https://real-debrid.com/device",
                              interval: max(3, d["interval"] as? Int ?? 5))
        default:
            return nil
        }
    }

    /// The account token once the user approves, nil while still waiting. Throws when the code is dead.
    static func pollSignIn(_ service: DebridService, _ code: DeviceCode) async throws -> String? {
        switch service {
        case .torbox:
            var r = URLRequest(url: URL(string: "\(tb)/user/auth/device/token")!)
            r.httpMethod = "POST"
            r.setValue("application/json", forHTTPHeaderField: "Content-Type")
            r.httpBody = try? JSONSerialization.data(withJSONObject: ["device_code": code.deviceCode])
            let (obj, _) = (try? await send(r)) ?? (nil, 0)
            return ((obj as? [String: Any])?["data"] as? [String: Any])?["access_token"] as? String
        case .premiumize:
            let (obj, _) = (try? await send(form("https://www.premiumize.me/token",
                                                 ["grant_type": "device_code", "code": code.deviceCode,
                                                  "client_id": BuildSecrets.premiumizeClientId]))) ?? (nil, 0)
            let d = obj as? [String: Any]
            if let token = d?["access_token"] as? String { return token }
            if let err = d?["error"] as? String, err != "authorization_pending", err != "slow_down" { throw Failure.badKey }
            return nil
        case .realDebrid:
            // Answers with an error until the person approves the code; keep waiting.
            let (obj, _) = (try? await send(get("\(rdOAuth)/device/credentials?client_id=\(rdClientId)&code=\(code.deviceCode)"))) ?? (nil, 0)
            guard let d = obj as? [String: Any], let id = d["client_id"] as? String, let secret = d["client_secret"] as? String else { return nil }
            let (tok, _) = try await send(form("\(rdOAuth)/token", ["client_id": id, "client_secret": secret, "code": code.deviceCode,
                                                                   "grant_type": "http://oauth.net/grant_type/device/1.0"]))
            guard let refresh = (tok as? [String: Any])?["refresh_token"] as? String else { throw Failure.badKey }
            return "\(rdPrefix)\(id):\(secret):\(refresh)"
        default:
            throw Failure.badKey
        }
    }

    // MARK: Cache check

    /// Which of [hashes] the service already has, so cached torrents can be tried first (like Android TV).
    /// `checked` are the hashes actually looked at; Real-Debrid only gets a few per call (see rdCached).
    /// Nil when the check could not be made.
    static func cached(_ hashes: [String], service: DebridService, key: String) async -> (hits: Set<String>, checked: Set<String>)? {
        let token = key.trimmingCharacters(in: .whitespacesAndNewlines)
        if service == .realDebrid { return await rdCached(hashes, key: token) }
        var hits: Set<String> = []
        for start in stride(from: 0, to: hashes.count, by: 100) {
            let chunk = Array(hashes[start..<min(start + 100, hashes.count)])
            switch service {
            case .torbox:
                var r = URLRequest(url: URL(string: "\(tb)/torrents/checkcached?format=object&list_files=false")!)
                r.httpMethod = "POST"
                r.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
                r.setValue("application/json", forHTTPHeaderField: "Content-Type")
                r.httpBody = try? JSONSerialization.data(withJSONObject: ["hashes": chunk])
                guard let (obj, status) = try? await send(r), status < 300 else { return nil }
                if let data = (obj as? [String: Any])?["data"] as? [String: Any] { hits.formUnion(data.keys.map { $0.lowercased() }) }
            case .premiumize:
                var r = form("https://www.premiumize.me/api/cache/check", [:], bearer: token)
                var allowed = CharacterSet.alphanumerics
                allowed.insert(charactersIn: "-._~")
                r.httpBody = chunk.map { "items%5B%5D=\($0.addingPercentEncoding(withAllowedCharacters: allowed) ?? $0)" }
                    .joined(separator: "&").data(using: .utf8)
                guard let (obj, _) = try? await send(r), let flags = (obj as? [String: Any])?["response"] as? [Bool] else { return nil }
                for (h, ok) in zip(chunk, flags) where ok { hits.insert(h) }
            case .realDebrid, .none:
                return nil
            }
        }
        return (hits, Set(hashes))
    }

    // MARK: File choice

    struct File {
        var id: Int
        var path: String
        var size: Int64
        var selected: Bool = false
    }

    /// The torrent's file for this title: the add-on's file index when it names a video, otherwise the episode
    /// that matches SxxEyy, otherwise the largest video.
    static func pick(_ files: [File], stream: StreamItem, season: Int?, episode: Int?, indexBase: Int) -> File? {
        let videos = files.filter { videoExtensions.contains(($0.path as NSString).pathExtension.lowercased()) }
        guard !videos.isEmpty else { return nil }
        if let name = stream.behaviorHints?.filename?.lowercased(),
           let hit = videos.first(where: { ($0.path as NSString).lastPathComponent.lowercased() == name }) {
            return hit
        }
        if let idx = stream.fileIdx, let hit = files.first(where: { $0.id == idx + indexBase }),
           videoExtensions.contains((hit.path as NSString).pathExtension.lowercased()) {
            return hit
        }
        if let s = season, let e = episode {
            let patterns = [String(format: "s%02de%02d", s, e), String(format: "s%de%02d", s, e), "\(s)x\(String(format: "%02d", e))"]
            let matches = videos.filter { f in
                let n = f.path.lowercased().replacingOccurrences(of: " ", with: "").replacingOccurrences(of: ".", with: "")
                return patterns.contains { n.contains($0) }
            }
            if let best = matches.max(by: { $0.size < $1.size }) { return best }
        }
        return videos.max { $0.size < $1.size }
    }

    // MARK: HTTP

    private static func send(_ request: URLRequest) async throws -> (Any?, Int) {
        var r = request
        r.timeoutInterval = 20
        do {
            let (data, response) = try await URLSession.shared.data(for: r)
            let status = (response as? HTTPURLResponse)?.statusCode ?? 0
            if status == 401 || status == 403 { throw Failure.badKey }
            return (try? JSONSerialization.jsonObject(with: data), status)
        } catch let f as Failure {
            throw f
        } catch {
            throw Failure.network
        }
    }

    private static func form(_ url: String, _ fields: [String: String], bearer: String? = nil, method: String = "POST") -> URLRequest {
        var r = URLRequest(url: URL(string: url)!)
        r.httpMethod = method
        if let bearer { r.setValue("Bearer \(bearer)", forHTTPHeaderField: "Authorization") }
        r.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        var allowed = CharacterSet.alphanumerics
        allowed.insert(charactersIn: "-._~")
        r.httpBody = fields.map { "\($0.key)=\($0.value.addingPercentEncoding(withAllowedCharacters: allowed) ?? $0.value)" }
            .joined(separator: "&").data(using: .utf8)
        return r
    }

    private static func get(_ url: String, bearer: String? = nil) -> URLRequest {
        var r = URLRequest(url: URL(string: url)!)
        if let bearer { r.setValue("Bearer \(bearer)", forHTTPHeaderField: "Authorization") }
        return r
    }

    // MARK: Real-Debrid

    private static let rd = "https://api.real-debrid.com/rest/1.0"
    private static let rdOAuth = "https://api.real-debrid.com/oauth/v2"
    private static let rdClientId = "X245A4XAIBGVM"
    /// After code sign-in the stored key is "rdoauth:<clientId>:<clientSecret>:<refreshToken>" (same as Android);
    /// a plain key is a private API token from real-debrid.com/apitoken.
    private static let rdPrefix = "rdoauth:"

    private actor RDTokens {
        var tokens: [String: (String, Date)] = [:]
        func get(_ k: String) -> String? { tokens[k].flatMap { $0.1 > Date() ? $0.0 : nil } }
        func set(_ k: String, _ token: String, until: Date) { tokens[k] = (token, until) }
    }
    private static let rdTokens = RDTokens()

    /// The bearer token for a Real-Debrid key, refreshing the short-lived access token of a code sign-in.
    static func rdBearer(_ key: String) async throws -> String {
        guard key.hasPrefix(rdPrefix) else { return key }
        if let hit = await rdTokens.get(key) { return hit }
        let parts = key.dropFirst(rdPrefix.count).split(separator: ":", maxSplits: 2).map(String.init)
        guard parts.count == 3 else { throw Failure.badKey }
        let (obj, _) = try await send(form("\(rdOAuth)/token", ["client_id": parts[0], "client_secret": parts[1], "code": parts[2],
                                                               "grant_type": "http://oauth.net/grant_type/device/1.0"]))
        guard let d = obj as? [String: Any], let token = d["access_token"] as? String else { throw Failure.badKey }
        let life = max(60, ((d["expires_in"] as? NSNumber)?.doubleValue ?? 3600) - 60)
        await rdTokens.set(key, token, until: Date().addingTimeInterval(life))
        return token
    }

    // MARK: Real-Debrid account safety
    //
    // Adding a magnet that is already in the account hands back that same torrent, so every add, select
    // and delete first checks the whole account. A hash in the account (any state) is only ever read:
    // never added, selected or deleted. Without a complete list nothing is added. A torrent is deleted
    // only when this app created it moments ago and it did not resolve. Work on one hash runs one at a
    // time, so a cache check can never delete a torrent that playback just kept.

    private struct RDTorrent { var id: String; var status: String }
    private struct RDSnapshot { var byHash: [String: RDTorrent]; var ids: Set<String> }

    private actor RDAccount {
        private var cached: (bearer: String, snapshot: RDSnapshot, until: Date)?
        private var held: Set<String> = []
        private var waiters: [String: [CheckedContinuation<Void, Never>]] = [:]

        func snapshot(_ bearer: String, maxAge: TimeInterval) -> RDSnapshot? {
            guard let c = cached, c.bearer == bearer, c.until > Date(),
                  c.until.addingTimeInterval(-60 + maxAge) > Date() else { return nil }
            return c.snapshot
        }
        func store(_ bearer: String, _ snapshot: RDSnapshot) {
            cached = (bearer, snapshot, Date().addingTimeInterval(60))
        }
        func remember(_ bearer: String, hash: String, torrent: RDTorrent) {
            guard var c = cached, c.bearer == bearer else { return }
            c.snapshot.byHash[hash] = torrent
            c.snapshot.ids.insert(torrent.id)
            cached = c
        }
        func acquire(_ key: String) async {
            if held.contains(key) {
                await withCheckedContinuation { waiters[key, default: []].append($0) }
            } else {
                held.insert(key)
            }
        }
        func release(_ key: String) {
            if var list = waiters[key], !list.isEmpty {
                let next = list.removeFirst()
                waiters[key] = list.isEmpty ? nil : list
                next.resume() // the lock passes straight to the next waiter
            } else {
                held.remove(key)
            }
        }
    }
    private static let rdAccount = RDAccount()
    private static let rdNewStatuses: Set<String> = ["magnet_conversion", "waiting_files_selection"]

    /// Every torrent in the account, or nil when the list could not be read completely.
    /// [maxAge]: right before an add the list may be only a few seconds old, so a torrent just added
    /// elsewhere is seen.
    private static func rdSnapshot(_ bearer: String, maxAge: TimeInterval = 60) async -> RDSnapshot? {
        if let hit = await rdAccount.snapshot(bearer, maxAge: maxAge) { return hit }
        var snapshot = RDSnapshot(byHash: [:], ids: [])
        // 50 pages of 1000. A bigger account counts as unreadable, so nothing new is added for it.
        for page in 1...50 {
            guard let (list, status) = try? await send(get("\(rd)/torrents?limit=1000&page=\(page)", bearer: bearer)),
                  (200..<300).contains(status) else { return nil }
            let rows: [[String: Any]]
            if status == 204 {
                rows = []
            } else {
                guard let parsed = list as? [[String: Any]] else { return nil }
                rows = parsed
            }
            for row in rows {
                guard let id = row["id"] as? String, !id.isEmpty else { return nil }
                snapshot.ids.insert(id)
                if let hash = (row["hash"] as? String)?.lowercased(), !hash.isEmpty {
                    snapshot.byHash[hash] = RDTorrent(id: id, status: (row["status"] as? String ?? "").lowercased())
                }
            }
            if rows.count < 1000 {
                await rdAccount.store(bearer, snapshot)
                return snapshot
            }
        }
        return nil
    }

    private static func rdDelete(_ id: String, bearer: String) async {
        // A separate task, so it still runs when the caller was cancelled.
        await Task { _ = try? await send(get("\(rd)/torrents/delete/\(id)", bearer: bearer).with(method: "DELETE")) }.value
    }

    private static func rdFiles(_ info: [String: Any]?) -> [File] {
        (info?["files"] as? [[String: Any]] ?? []).compactMap { f -> File? in
            guard let fid = (f["id"] as? NSNumber)?.intValue, let path = f["path"] as? String else { return nil }
            return File(id: fid, path: path, size: (f["bytes"] as? NSNumber)?.int64Value ?? 0,
                        selected: (f["selected"] as? NSNumber)?.intValue == 1)
        }
    }

    /// The link of [fileId]: a finished torrent's links follow its selected files in id order.
    private static func rdLink(_ info: [String: Any]?, fileId: Int) -> String? {
        guard (info?["status"] as? String) == "downloaded" else { return nil }
        let links = (info?["links"] as? [String] ?? []).filter { !$0.isEmpty }
        let selected = rdFiles(info).filter(\.selected).sorted { $0.id < $1.id }
        if selected.count == links.count {
            guard let index = selected.firstIndex(where: { $0.id == fileId }) else { return nil }
            return links[index]
        }
        return links.count == 1 ? links[0] : nil
    }

    private static func rdUnrestrict(_ link: String, bearer: String) async throws -> URL {
        let (un, _) = try await send(form("\(rd)/unrestrict/link", ["link": link], bearer: bearer))
        if let s = (un as? [String: Any])?["download"] as? String, let url = URL(string: s) { return url }
        throw Failure.network
    }

    /// Real-Debrid turned off its cache lookup in late 2024. What can still be known: torrents already finished
    /// in the account play at once, and for a few more hashes that are not in the account, adding the magnet and
    /// selecting its files shows "downloaded" straight away when cached. Only that probe torrent is deleted again.
    private static func rdCached(_ hashes: [String], key: String) async -> (hits: Set<String>, checked: Set<String>)? {
        guard let bearer = try? await rdBearer(key), let account = await rdSnapshot(bearer) else { return nil }
        var hits = Set(hashes.filter { account.byHash[$0]?.status == "downloaded" })
        var checked = hits
        // Fixed budget per call keeps us far under Real-Debrid's 250 requests a minute.
        let toProbe = Array(hashes.filter { account.byHash[$0] == nil }.prefix(8))
        await withTaskGroup(of: (String, Bool?).self) { group in
            for h in toProbe { group.addTask { (h, await rdProbe(h, bearer: bearer)) } }
            for await (h, cached) in group {
                guard let cached else { continue }
                checked.insert(h)
                if cached { hits.insert(h) }
            }
        }
        return (hits, checked)
    }

    /// True when cached, false when it would have to download, nil when it could not tell (or it is the user's).
    private static func rdProbe(_ hash: String, bearer: String) async -> Bool? {
        let lock = "\(bearer)|\(hash)"
        await rdAccount.acquire(lock)
        let result = await rdProbeLocked(hash, bearer: bearer)
        await rdAccount.release(lock)
        return result
    }

    private static func rdProbeLocked(_ hash: String, bearer: String) async -> Bool? {
        // Re-read under the lock: playback may have just kept this torrent.
        guard let account = await rdSnapshot(bearer, maxAge: 5), account.byHash[hash] == nil,
              let (added, _) = try? await send(form("\(rd)/torrents/addMagnet", ["magnet": "magnet:?xt=urn:btih:\(hash)"], bearer: bearer)),
              let id = (added as? [String: Any])?["id"] as? String, !account.ids.contains(id),
              let (first, _) = try? await send(get("\(rd)/torrents/info/\(id)", bearer: bearer)),
              let status = (first as? [String: Any])?["status"] as? String, rdNewStatuses.contains(status) else { return nil }
        // Only now is it known to be the probe torrent this call created.
        var cached: Bool? = nil
        if (try? await send(form("\(rd)/torrents/selectFiles/\(id)", ["files": "all"], bearer: bearer))) != nil,
           let (info, _) = try? await send(get("\(rd)/torrents/info/\(id)", bearer: bearer)) {
            cached = ((info as? [String: Any])?["status"] as? String) == "downloaded"
        }
        await rdDelete(id, bearer: bearer)
        return cached
    }

    private static func realDebrid(hash: String, magnet: String, stream: StreamItem, season: Int?, episode: Int?, key: String) async throws -> URL {
        let lock = "\(key)|\(hash)"
        await rdAccount.acquire(lock)
        do {
            let url = try await realDebridLocked(hash: hash, magnet: magnet, stream: stream, season: season, episode: episode, key: key)
            await rdAccount.release(lock)
            return url
        } catch {
            await rdAccount.release(lock)
            throw error
        }
    }

    private static func realDebridLocked(hash: String, magnet: String, stream: StreamItem, season: Int?, episode: Int?, key: String) async throws -> URL {
        // Nothing is added without the full account list: the add could hit the user's torrent.
        guard let account = await rdSnapshot(key, maxAge: 5) else { throw Failure.network }
        if let owned = account.byHash[hash] {
            return try await rdExisting(id: owned.id, stream: stream, season: season, episode: episode, key: key)
        }
        let (added, _) = try await send(form("\(rd)/torrents/addMagnet", ["magnet": magnet], bearer: key))
        guard let id = (added as? [String: Any])?["id"] as? String else { throw Failure.network }
        if account.ids.contains(id) {
            return try await rdExisting(id: id, stream: stream, season: season, episode: episode, key: key)
        }
        let (infoObj, _) = try await send(get("\(rd)/torrents/info/\(id)", bearer: key))
        let info = infoObj as? [String: Any]
        guard let status = info?["status"] as? String, rdNewStatuses.contains(status) else {
            // Further along than a fresh add, so it was already there. Read it only.
            return try await rdExisting(id: id, stream: stream, season: season, episode: episode, key: key)
        }
        // From here the torrent is the one this call just created; it is deleted unless it plays.
        do {
            guard let file = pick(rdFiles(info), stream: stream, season: season, episode: episode, indexBase: 1) else {
                throw Failure.noFile
            }
            _ = try await send(form("\(rd)/torrents/selectFiles/\(id)", ["files": String(file.id)], bearer: key))
            // Cached torrents are ready at once. Give it a few seconds, then give up so the next source is tried.
            for _ in 0..<6 {
                let (now, _) = try await send(get("\(rd)/torrents/info/\(id)", bearer: key))
                let obj = now as? [String: Any]
                if (obj?["status"] as? String) == "downloaded" {
                    guard let link = rdLink(obj, fileId: file.id) else { throw Failure.noFile }
                    let url = try await rdUnrestrict(link, bearer: key)
                    await rdAccount.remember(key, hash: hash, torrent: RDTorrent(id: id, status: "downloaded"))
                    return url
                }
                try? await Task.sleep(nanoseconds: 800_000_000)
            }
            throw Failure.notCached
        } catch {
            await rdDelete(id, bearer: key)
            throw error
        }
    }

    /// A torrent already in the account: read only, never selected, re-selected or deleted.
    private static func rdExisting(id: String, stream: StreamItem, season: Int?, episode: Int?, key: String) async throws -> URL {
        let (infoObj, _) = try await send(get("\(rd)/torrents/info/\(id)", bearer: key))
        let info = infoObj as? [String: Any]
        guard (info?["status"] as? String) == "downloaded" else { throw Failure.notCached }
        guard let file = pick(rdFiles(info), stream: stream, season: season, episode: episode, indexBase: 1) else { throw Failure.noFile }
        // A file the user did not select has no link, and selecting it would change their torrent.
        guard file.selected, let link = rdLink(info, fileId: file.id) else { throw Failure.notCached }
        return try await rdUnrestrict(link, bearer: key)
    }

    // MARK: TorBox

    private static let tb = "https://api.torbox.app/v1/api"

    private static func torbox(hash: String, magnet: String, stream: StreamItem, season: Int?, episode: Int?, key: String) async throws -> URL {
        let (cached, _) = try await send(get("\(tb)/torrents/checkcached?hash=\(hash)&format=list", bearer: key))
        let cachedList = (cached as? [String: Any])?["data"] as? [Any]
        if cachedList == nil || cachedList?.isEmpty == true { throw Failure.notCached }
        let boundary = "meowio-\(UUID().uuidString)"
        var create = URLRequest(url: URL(string: "\(tb)/torrents/createtorrent")!)
        create.httpMethod = "POST"
        create.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization")
        create.setValue("multipart/form-data; boundary=\(boundary)", forHTTPHeaderField: "Content-Type")
        // add_only_if_cached: never start a download in the user's account.
        create.httpBody = ("--\(boundary)\r\nContent-Disposition: form-data; name=\"magnet\"\r\n\r\n\(magnet)\r\n"
            + "--\(boundary)\r\nContent-Disposition: form-data; name=\"add_only_if_cached\"\r\n\r\ntrue\r\n--\(boundary)--\r\n").data(using: .utf8)
        let (made, _) = try await send(create)
        guard let data = (made as? [String: Any])?["data"] as? [String: Any],
              let tid = (data["torrent_id"] as? NSNumber)?.intValue ?? (data["id"] as? NSNumber)?.intValue else { throw Failure.network }
        for _ in 0..<6 {
            let (list, _) = try await send(get("\(tb)/torrents/mylist?id=\(tid)&bypass_cache=true", bearer: key))
            if let t = (list as? [String: Any])?["data"] as? [String: Any], let raw = t["files"] as? [[String: Any]], !raw.isEmpty {
                let files = raw.compactMap { f -> File? in
                    guard let fid = (f["id"] as? NSNumber)?.intValue else { return nil }
                    let path = (f["name"] as? String) ?? (f["short_name"] as? String) ?? ""
                    return File(id: fid, path: path, size: (f["size"] as? NSNumber)?.int64Value ?? 0)
                }
                guard let file = pick(files, stream: stream, season: season, episode: episode, indexBase: 0) else { throw Failure.noFile }
                let (dl, _) = try await send(get("\(tb)/torrents/requestdl?token=\(key)&torrent_id=\(tid)&file_id=\(file.id)&redirect=false"))
                if let s = (dl as? [String: Any])?["data"] as? String, let url = URL(string: s) { return url }
                throw Failure.network
            }
            try? await Task.sleep(nanoseconds: 800_000_000)
        }
        throw Failure.notCached
    }

    // MARK: Premiumize

    private static func premiumize(magnet: String, stream: StreamItem, season: Int?, episode: Int?, key: String) async throws -> URL {
        // Bearer works for both an API key and a device sign-in token (what the Android apps store and sync).
        let (res, _) = try await send(form("https://www.premiumize.me/api/transfer/directdl", ["src": magnet], bearer: key))
        guard let obj = res as? [String: Any] else { throw Failure.network }
        guard (obj["status"] as? String) == "success" else {
            let msg = (obj["message"] as? String ?? "").lowercased()
            throw msg.contains("api") || msg.contains("auth") ? Failure.badKey : Failure.notCached
        }
        let content = obj["content"] as? [[String: Any]] ?? []
        var links: [Int: String] = [:]
        let files = content.enumerated().compactMap { (i, f) -> File? in
            guard let path = f["path"] as? String, let link = (f["stream_link"] as? String) ?? (f["link"] as? String) else { return nil }
            links[i] = (f["link"] as? String) ?? link
            return File(id: i, path: path, size: (f["size"] as? NSNumber)?.int64Value ?? 0)
        }
        guard let file = pick(files, stream: stream, season: season, episode: episode, indexBase: 0),
              let s = links[file.id], let url = URL(string: s) else { throw Failure.noFile }
        return url
    }
}

private extension URLRequest {
    func with(method: String) -> URLRequest {
        var r = self
        r.httpMethod = method
        return r
    }
}
