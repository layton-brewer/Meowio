import SwiftUI
import CoreImage

/// Checks the Meowio releases for a newer version, like the in-app updater on Android.
/// Apple TV apps are sideloaded and tvOS has no way for an app to install another build of itself, no browser to
/// download from and nowhere to open a file, so this tells the user an update exists, what is new, and gives a QR code
/// that opens the release page on a phone (where the new Meowio-tvos.ipa can be downloaded and sideloaded).
@MainActor
final class UpdateChecker: ObservableObject {
    enum State: Equatable {
        case idle, checking, upToDate, available(String), failed
    }

    @Published private(set) var state: State = .idle
    /// The release page of the newest version, and its notes.
    @Published private(set) var releaseURL = "https://github.com/layton-brewer/Meowio/releases/latest"
    @Published private(set) var notes = ""

    static var currentVersion: String {
        Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? ""
    }

    func check() async {
        state = .checking
        // Apple TV ships on the same "Meowio vX.Y.Z" page as every other app, so the latest release is the one to check.
        guard let url = URL(string: "https://api.github.com/repos/layton-brewer/Meowio/releases/latest") else {
            state = .failed
            return
        }
        var request = URLRequest(url: url)
        request.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        request.setValue("Meowio", forHTTPHeaderField: "User-Agent")
        request.timeoutInterval = 15
        do {
            let (data, response) = try await URLSession.shared.data(for: request)
            guard (response as? HTTPURLResponse)?.statusCode == 200,
                  let json = try JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let tag = json["tag_name"] as? String else {
                await checkReleasePage()
                return
            }
            if let page = json["html_url"] as? String { releaseURL = page }
            notes = Self.whatsNew(json["body"] as? String ?? "")
            state = Self.isNewer(tag, than: Self.currentVersion) ? .available(tag) : .upToDate
        } catch {
            await checkReleasePage()
        }
    }

    /// The GitHub API allows 60 unauthenticated requests an hour per network, shared by every device at
    /// home. When it refuses, the release page still redirects to the latest tag (as on the other apps).
    private func checkReleasePage() async {
        guard let url = URL(string: "https://github.com/layton-brewer/Meowio/releases/latest") else {
            state = .failed
            return
        }
        var request = URLRequest(url: url)
        request.httpMethod = "HEAD"
        request.setValue("Meowio", forHTTPHeaderField: "User-Agent")
        request.timeoutInterval = 15
        guard let (_, response) = try? await URLSession.shared.data(for: request),
              let final = response.url?.absoluteString,
              let range = final.range(of: "/releases/tag/") else {
            state = .failed
            return
        }
        let tag = String(final[range.upperBound...]).components(separatedBy: CharacterSet(charactersIn: "?#")).first ?? ""
        guard tag.hasPrefix("v"), !tag.contains("-") else {
            state = .failed
            return
        }
        releaseURL = final
        notes = ""
        state = Self.isNewer(tag, than: Self.currentVersion) ? .available(tag) : .upToDate
    }

    /// The release text before the download table, which is what changed in this version.
    static func whatsNew(_ body: String) -> String {
        var kept: [String] = []
        for line in body.components(separatedBy: .newlines) {
            if line.lowercased().hasPrefix("## download") || line.lowercased().hasPrefix("## install") { break }
            if line.hasPrefix("#") { continue }
            kept.append(line.replacingOccurrences(of: "**", with: "").replacingOccurrences(of: "`", with: ""))
        }
        return kept.joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// Compares dotted version numbers, ignoring a leading "v" and any "-suffix".
    static func isNewer(_ remote: String, than local: String) -> Bool {
        func parts(_ v: String) -> [Int] {
            let trimmed = v.hasPrefix("v") ? String(v.dropFirst()) : v
            let core = trimmed.split(separator: "-").first.map(String.init) ?? trimmed
            return core.split(separator: ".").map { Int($0) ?? 0 }
        }
        let r = parts(remote), l = parts(local)
        for i in 0..<max(r.count, l.count) {
            let a = i < r.count ? r[i] : 0, b = i < l.count ? l[i] : 0
            if a != b { return a > b }
        }
        return false
    }
}

/// Update notice with a QR code for the release page.
struct UpdateCard: View {
    let tag: String
    let url: String
    let notes: String

    var body: some View {
        HStack(alignment: .top, spacing: 40) {
            if let code = QRCode.image(url) {
                Image(uiImage: code).interpolation(.none).resizable().scaledToFit()
                    .frame(width: 220, height: 220)
                    .padding(12).background(.white, in: RoundedRectangle(cornerRadius: 16))
            }
            VStack(alignment: .leading, spacing: 12) {
                Label("Meowio \(tag) is out", systemImage: "arrow.down.circle").font(.headline)
                Text("Scan the code with your phone to open the release page, download Meowio-tvos.ipa and sideload it over this version. Your settings and library stay.")
                    .font(.callout)
                if !notes.isEmpty {
                    Text(notes).font(.caption).foregroundStyle(.secondary).lineLimit(5)
                }
            }
        }
        .padding(24)
        .glass()
    }
}

enum QRCode {
    static func image(_ text: String) -> UIImage? {
        guard let filter = CIFilter(name: "CIQRCodeGenerator") else { return nil }
        filter.setValue(Data(text.utf8), forKey: "inputMessage")
        filter.setValue("M", forKey: "inputCorrectionLevel")
        guard let output = filter.outputImage?.transformed(by: CGAffineTransform(scaleX: 8, y: 8)),
              let cg = CIContext().createCGImage(output, from: output.extent) else { return nil }
        return UIImage(cgImage: cg)
    }
}
