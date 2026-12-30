import Foundation
import Capacitor
// The module is named ZipArchive with Swift Package Manager and SSZipArchive with CocoaPods
#if canImport(ZipArchive)
import ZipArchive
#else
import SSZipArchive
#endif

/**
 * Zip file manipulation plugin for Capacitor
 */
@objc(ZipPlugin)
public class ZipPlugin: CAPPlugin, CAPBridgedPlugin {
    public let identifier = "ZipPlugin"
    public let jsName = "Zip"
    public let pluginMethods: [CAPPluginMethod] = [
        CAPPluginMethod(name: "echo", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "zip", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "unzip", returnType: CAPPluginReturnPromise)
    ]
    private let fileManager = FileManager.default
    
    override public func load() {
        print("ZipPlugin: Plugin loaded")
    }
    
    @objc func echo(_ call: CAPPluginCall) {
        let value = call.getString("value") ?? ""
        call.resolve([
            "value": value
        ])
    }

    // ディレクトリ内の全ファイルサイズを計算
    private func calculateTotalSize(at path: String) -> UInt64 {
        var totalSize: UInt64 = 0
        guard let enumerator = fileManager.enumerator(atPath: path) else { return 0 }
        
        while let filePath = enumerator.nextObject() as? String {
            let fullPath = (path as NSString).appendingPathComponent(filePath)
            do {
                let attrs = try fileManager.attributesOfItem(atPath: fullPath)
                if attrs[.type] as? FileAttributeType == .typeRegular {
                    totalSize += attrs[.size] as? UInt64 ?? 0
                }
            } catch {
                print("Error calculating size for \(fullPath): \(error)")
            }
        }
        return totalSize
    }
    
    @objc func zip(_ call: CAPPluginCall) {
        guard let sourcePath = call.getString("sourcePath") else {
            call.reject("Must provide source path")
            return
        }
        
        guard let destinationPath = call.getString("destinationPath") else {
            call.reject("Must provide destination path")
            return
        }
        
        guard let normalizedSourcePath = normalizePath(sourcePath),
              let normalizedDestPath = normalizePath(destinationPath) else {
            call.reject("Invalid file path")
            return
        }

        // 同じファイルかどうかは文字列で比較するため、表記の違いを吸収した実際のパスに揃える
        let canonicalSourcePath = canonicalPath(normalizedSourcePath)
        let canonicalDestPath = canonicalPath(normalizedDestPath)

        let files = call.getArray("files", String.self)
        if files == nil, call.getArray("files") != nil {
            // 指定なしとみなすとディレクトリ全体を圧縮してしまうため、エラーにする
            call.reject("Error parsing files array: all elements must be strings")
            return
        }

        var isDirectory: ObjCBool = false
        guard fileManager.fileExists(atPath: normalizedSourcePath, isDirectory: &isDirectory) else {
            call.reject("Source path does not exist")
            return
        }
        // 出力先を開いた時点で元のファイルが空になってしまうため、先に弾く
        guard canonicalSourcePath != canonicalDestPath else {
            call.reject("Source path and destination path must be different")
            return
        }

        // 単一ファイルの場合は files を無視し、そのファイルだけをファイル名で圧縮
        let source = normalizedSourcePath as NSString
        let directory = isDirectory.boolValue ? canonicalSourcePath : source.deletingLastPathComponent
        let targets: [String]? = isDirectory.boolValue ? files : [source.lastPathComponent]
        if let targets = targets {
            DispatchQueue.global(qos: .userInitiated).async {
                self.zipFiles(targets, in: directory, to: canonicalDestPath, call: call)
            }
            return
        }

        // 圧縮前に全体のサイズを計算
        let totalSize = calculateTotalSize(at: canonicalSourcePath)
        var processedSize: UInt64 = 0
        
        DispatchQueue.global(qos: .userInitiated).async {
            do {
                let success = SSZipArchive.createZipFile(atPath: canonicalDestPath,
                                                       withContentsOfDirectory: canonicalSourcePath,
                                                       keepParentDirectory: false,
                                                       compressionLevel: -1,
                                                       password: nil,
                                                       aes: false,
                                                       progressHandler: { (entryNumber, total) in
                    // エントリごとにファイルサイズを加算
                    if let currentFile = self.fileManager.enumerator(atPath: canonicalSourcePath)?
                        .allObjects[Int(entryNumber) - 1] as? String {
                        let fullPath = (canonicalSourcePath as NSString)
                            .appendingPathComponent(currentFile)
                        if let attrs = try? self.fileManager.attributesOfItem(atPath: fullPath),
                           attrs[.type] as? FileAttributeType == .typeRegular {
                            processedSize += attrs[.size] as? UInt64 ?? 0
                        }
                    }
                    
                    self.notifyListeners("zipProgress", data: [
                        "loaded": Int(processedSize),
                        "total": Int(totalSize)
                    ])
                })
                
                if success {
                    // 最終プログレス更新
                    self.notifyListeners("zipProgress", data: [
                        "loaded": Int(totalSize),
                        "total": Int(totalSize)
                    ])
                    call.resolve()
                } else {
                    call.reject("Failed to create zip file")
                }
            } catch {
                call.reject("Error creating zip file: \(error.localizedDescription)")
            }
        }
    }

    // 指定されたファイルだけを、directory からの相対パスを保ったまま圧縮
    private func zipFiles(_ files: [String], in directory: String, to destinationPath: String, call: CAPPluginCall) {
        var entries: [(name: String, path: String, size: UInt64)] = []
        for name in files {
            let path = (directory as NSString).appendingPathComponent(name)
            var isDirectory: ObjCBool = false

            // 存在しないファイルと、出力先のZIPファイル自身は飛ばす
            guard canonicalPath(path) != destinationPath,
                  fileManager.fileExists(atPath: path, isDirectory: &isDirectory) else {
                continue
            }
            // SSZipArchiveはディレクトリを渡しても失敗せず空のエントリを書き込むため、先に弾く
            if isDirectory.boolValue {
                call.reject("Error creating zip file: \(name) is a directory")
                return
            }

            let attrs = try? fileManager.attributesOfItem(atPath: path)
            entries.append((name: name, path: path, size: attrs?[.size] as? UInt64 ?? 0))
        }

        let totalSize = entries.reduce(UInt64(0)) { $0 + $1.size }
        var processedSize: UInt64 = 0

        let archive = SSZipArchive(path: destinationPath)
        guard archive.open() else {
            call.reject("Failed to create zip file")
            return
        }

        var success = true
        for entry in entries {
            success = archive.writeFile(atPath: entry.path,
                                        withFileName: entry.name,
                                        compressionLevel: -1,
                                        password: nil,
                                        aes: false)
            if !success { break }

            processedSize += entry.size
            notifyListeners("zipProgress", data: [
                "loaded": Int(processedSize),
                "total": Int(totalSize)
            ])
        }

        // 書き込みに失敗した場合も必ず閉じる
        let closed = archive.close()
        guard success, closed else {
            call.reject("Failed to create zip file")
            return
        }

        // 最終プログレス更新
        notifyListeners("zipProgress", data: [
            "loaded": Int(totalSize),
            "total": Int(totalSize)
        ])
        call.resolve()
    }

    @objc func unzip(_ call: CAPPluginCall) {
        guard let sourceFile = call.getString("sourceFile"),
              let destinationPath = call.getString("destinationPath") else {
            call.reject("Both sourceFile and destinationPath are required")
            return
        }
        
        guard let normalizedSourcePath = normalizePath(sourceFile),
              let normalizedDestPath = normalizePath(destinationPath) else {
            call.reject("Invalid file path")
            return
        }
        
        guard fileManager.fileExists(atPath: normalizedSourcePath) else {
            call.reject("Source file does not exist")
            return
        }
        
        var processedSize: UInt64 = 0
        
        DispatchQueue.global(qos: .userInitiated).async {
            // 進捗は展開後のサイズで数えるため、合計もZIPファイル自体のサイズではなく展開後のサイズにする
            let totalSize = SSZipArchive.payloadSizeForArchive(atPath: normalizedSourcePath, error: nil).uint64Value
            var unsafeLink: String?

            do {
                let success = SSZipArchive.unzipFile(atPath: normalizedSourcePath,
                                                   toDestination: normalizedDestPath,
                                                   overwrite: true,
                                                   password: nil,
                                                   progressHandler: { (entry, fileInfo, entryNumber, total) in
                    // 後続のエントリがリンク経由で展開先の外に書き込まれないよう、次のエントリに進む前に取り除く
                    if self.removeUnsafeSymbolicLink(at: (normalizedDestPath as NSString).appendingPathComponent(entry)) {
                        unsafeLink = entry
                    }

                    // エントリごとのサイズを加算
                    processedSize += UInt64(fileInfo.uncompressed_size)
                    
                    self.notifyListeners("zipProgress", data: [
                        "loaded": Int(processedSize),
                        "total": Int(totalSize)
                    ])
                })
                
                if let unsafeLink = unsafeLink {
                    call.reject("Error unzipping file: Symbolic link may point outside of the destination directory: \(unsafeLink)")
                } else if success {
                    // 最終プログレス更新
                    self.notifyListeners("zipProgress", data: [
                        "loaded": Int(totalSize),
                        "total": Int(totalSize)
                    ])
                    self.setDefaultPermissions(path: normalizedDestPath)
                    call.resolve()
                } else {
                    call.reject("Failed to unzip file")
                }
            } catch {
                call.reject("Error unzipping file: \(error.localizedDescription)")
            }
        }
    }
    
    // 展開先の外を指しうるシンボリックリンクなら、削除して true を返す
    // iOS 15.5未満で使われるZipArchive 2.4系は、リンク先を確認せずに展開する(CVE-2022-36943)
    private func removeUnsafeSymbolicLink(at path: String) -> Bool {
        guard let target = try? fileManager.destinationOfSymbolicLink(atPath: path) else { return false }
        // ".." の行き先は途中にある別のリンクによって変わるため、含まれていれば外を指しうるとみなす
        guard target.hasPrefix("/") || (target as NSString).pathComponents.contains("..") else { return false }
        try? fileManager.removeItem(atPath: path)
        return true
    }
    
    // パスの正規化とサンドボックスチェック
    private func normalizePath(_ path: String) -> String? {
        // file:// URLの処理
        if path.hasPrefix("file://") {
            if let url = URL(string: path),
               let filePath = try? url.path.removingPercentEncoding {
                return filePath
            }
            return nil
        }
        
        // documents/ プレフィックスの処理
        if path.hasPrefix("documents/") {
            let documentsPath = NSSearchPathForDirectoriesInDomains(.documentDirectory, .userDomainMask, true)[0]
            let relativePath = String(path.dropFirst("documents/".count))
            return (documentsPath as NSString).appendingPathComponent(relativePath)
        }
        
        // 絶対パスの処理
        if path.hasPrefix("/") {
            return path
        }
        
        // 相対パスの処理
        let documentsPath = NSSearchPathForDirectoriesInDomains(.documentDirectory, .userDomainMask, true)[0]
        return (documentsPath as NSString).appendingPathComponent(path)
    }
    
    // "/./" やシンボリックリンクなどの表記の違いを吸収した、実際のパスを返す
    // まだ存在しないファイルは、親ディレクトリの実際のパスから求める
    private func canonicalPath(_ path: String) -> String {
        // SSZipArchiveが書き込むときと同じファイル名の表現(濁点などの正規化)に揃える
        let path = String(cString: (path as NSString).fileSystemRepresentation)
        if let resolved = realpath(path, nil) {
            defer { free(resolved) }
            return String(cString: resolved)
        }

        guard let resolvedParent = realpath((path as NSString).deletingLastPathComponent, nil) else {
            return path
        }
        defer { free(resolvedParent) }
        return (String(cString: resolvedParent) as NSString)
            .appendingPathComponent((path as NSString).lastPathComponent)
    }
    
    // デフォルトのファイルパーミッション設定
    private func setDefaultPermissions(path: String) {
        guard let enumerator = fileManager.enumerator(atPath: path) else { return }
        
        while let filePath = enumerator.nextObject() as? String {
            let fullPath = (path as NSString).appendingPathComponent(filePath)
            var isDirectory: ObjCBool = false
            
            if fileManager.fileExists(atPath: fullPath, isDirectory: &isDirectory) {
                do {
                    try fileManager.setAttributes([
                        .posixPermissions: isDirectory.boolValue ? 0o755 : 0o644
                    ], ofItemAtPath: fullPath)
                } catch {
                    print("Failed to set permissions for \(fullPath): \(error.localizedDescription)")
                }
            }
        }
    }
} 
