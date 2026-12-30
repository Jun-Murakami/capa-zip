package com.getcursor.plugins.zip;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.OpenableColumns;
import android.util.Log;
import com.getcapacitor.JSObject;
import com.getcapacitor.JSArray;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

@CapacitorPlugin(
    name = "Zip",
    permissions = {
        @Permission(
            strings = {
                android.Manifest.permission.READ_EXTERNAL_STORAGE,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            },
            alias = "storage"
        )
    }
)
public class ZipPlugin extends Plugin {
    private static final String TAG = "ZipPlugin";

    private String getFilePathFromUri(String uriString) {
        try {
            Uri uri = Uri.parse(uriString);
            if (uri.getScheme() != null) {
                if (uri.getScheme().equals("file")) {
                    return uri.getPath();
                } else if (uri.getScheme().equals("content")) {
                    try {
                        return getContentPathFromUri(getContext(), uri);
                    } catch (Exception e) {
                        Log.e(TAG, "Error getting real path from URI", e);
                        return null;
                    }
                }
            }
            // Directory.Data に相当するディレクトリを使用
            File internalDir = getContext().getFilesDir();
            File resolvedFile = new File(internalDir, uriString);
            return resolvedFile.getAbsolutePath();
        } catch (Exception e) {
            Log.e(TAG, "Error parsing URI", e);
            return uriString;
        }
    }

    private String getContentPathFromUri(Context context, Uri uri) throws Exception {
        try (Cursor cursor = context.getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                String displayName = nameColumn >= 0 ? cursor.getString(nameColumn) : null;
                File tempFile = new File(context.getCacheDir(), toSafeFileName(displayName));
                try (InputStream is = context.getContentResolver().openInputStream(uri);
                     FileOutputStream fos = new FileOutputStream(tempFile)) {
                    byte[] buffer = new byte[8192];
                    int bytesRead;
                    while ((bytesRead = is.read(buffer)) != -1) {
                        fos.write(buffer, 0, bytesRead);
                    }
                    return tempFile.getAbsolutePath();
                }
            }
        }
        return null;
    }

    /**
     * Reduces a display name to its last path segment. The name comes from another app's
     * ContentProvider, so it may contain "../" to point outside the directory it is joined to.
     */
    private static String toSafeFileName(String displayName) {
        String name = displayName == null ? "" : new File(displayName).getName();
        return name.isEmpty() || name.equals(".") || name.equals("..") ? "file" : name;
    }

    private void addToZip(File file, String fileName, ZipOutputStream zos, byte[] buffer) throws IOException {
        FileInputStream fis = new FileInputStream(file);
        ZipEntry zipEntry = new ZipEntry(fileName);
        zos.putNextEntry(zipEntry);

        long fileSize = file.length();
        long processedSize = 0;
        int length;

        while ((length = fis.read(buffer)) > 0) {
            zos.write(buffer, 0, length);
            processedSize += length;

            // Notify progress
            JSObject progress = new JSObject();
            progress.put("loaded", processedSize);
            progress.put("total", fileSize);
            notifyListeners("zipProgress", progress);
        }

        zos.closeEntry();
        fis.close();
    }

    private long calculateTotalSize(File directory) {
        long size = 0;
        File[] files = directory.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isFile()) {
                    size += file.length();
                } else if (file.isDirectory()) {
                    size += calculateTotalSize(file);
                }
            }
        }
        return size;
    }

    @PluginMethod(returnType = PluginMethod.RETURN_PROMISE)
    public void zip(PluginCall call) {
        String sourcePath = getFilePathFromUri(call.getString("sourcePath"));
        String destinationPath = getFilePathFromUri(call.getString("destinationPath"));
        JSArray filesArray = call.getArray("files");

        if (sourcePath == null || destinationPath == null) {
            call.reject("Source path and destination path are required");
            return;
        }

        List<String> fileList = null;
        if (filesArray != null) {
            fileList = new ArrayList<>();
            for (int i = 0; i < filesArray.length(); i++) {
                Object file = filesArray.opt(i);
                if (!(file instanceof String)) {
                    // 文字列に変換すると存在しないファイルとして無視され、空のZIPで成功してしまうため、エラーにする
                    call.reject("Error parsing files array: all elements must be strings");
                    return;
                }
                fileList.add((String) file);
            }
        }

        try {
            File sourceFile = new File(sourcePath);
            if (!sourceFile.exists()) {
                Log.e(TAG, "Source path does not exist: " + sourcePath);
                call.reject("Source path does not exist");
                return;
            }
            // 出力先を開いた時点で元のファイルが空になってしまうため、先に弾く
            File destinationFile = new File(destinationPath).getCanonicalFile();
            if (sourceFile.getCanonicalFile().equals(destinationFile)) {
                call.reject("Source path and destination path must be different");
                return;
            }

            // Calculate total size
            long totalSize = sourceFile.isDirectory() ? calculateTotalSize(sourceFile) : sourceFile.length();
            long processedSize = 0;

            FileOutputStream fos = new FileOutputStream(destinationPath);
            ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(fos));
            byte[] buffer = new byte[8192]; // Increased buffer size

            if (sourceFile.isDirectory()) {
                if (fileList != null) {
                    // 特定のファイルのみを圧縮(存在しないファイルと、出力先のZIPファイル自身は飛ばす)
                    for (String filePath : fileList) {
                        File file = new File(sourceFile, filePath);
                        if (file.exists() && !file.getCanonicalFile().equals(destinationFile)) {
                            addToZip(file, filePath, zos, buffer);
                            processedSize += file.length();
                        }
                    }
                } else {
                    // ディレクトリ全体を圧縮
                    addDirectoryToZip(sourceFile, "", destinationFile, zos, buffer);
                }
            } else {
                // 単一ファイルの圧縮
                addToZip(sourceFile, sourceFile.getName(), zos, buffer);
            }

            zos.close();
            
            // Final progress update
            JSObject finalProgress = new JSObject();
            finalProgress.put("loaded", totalSize);
            finalProgress.put("total", totalSize);
            notifyListeners("zipProgress", finalProgress);

            JSObject ret = new JSObject();
            ret.put("success", true);
            call.resolve(ret);

        } catch (IOException e) {
            Log.e(TAG, "Error creating zip file", e);
            call.reject("Error creating zip file: " + e.getMessage());
        }
    }

    /**
     * Resolves a zip entry against the destination directory, rejecting names such as "../evil.txt"
     * that would escape it (Zip Slip). Android only rejects these itself on 14+ with targetSdk 34+.
     */
    private File resolveEntry(File destDir, ZipEntry entry) throws IOException {
        File file = new File(destDir, entry.getName()).getCanonicalFile();
        String destPrefix = destDir.getCanonicalPath() + File.separator;
        String entryPath = file.getPath();
        if (entry.isDirectory()) {
            // A "./" entry is the destination directory itself, which is harmless
            entryPath += File.separator;
        }
        if (!entryPath.startsWith(destPrefix)) {
            throw new IOException("Zip entry is outside of the destination directory: " + entry.getName());
        }
        return file;
    }

    /**
     * ZipInputStream treats data it cannot recognize as the end of the archive, so a damaged zip looks like
     * one with fewer (or no) entries. Checks the count against the zip's own directory to detect that.
     */
    private static void verifyEntryCount(File zipFile, int entryCount) throws IOException {
        try (ZipFile zip = new ZipFile(zipFile)) {
            if (zip.size() != entryCount) {
                throw new ZipException("Zip file is corrupted: read " + entryCount + " of " + zip.size() + " entries");
            }
        }
    }

    @PluginMethod(returnType = PluginMethod.RETURN_PROMISE)
    public void unzip(PluginCall call) {
        String sourceFile = getFilePathFromUri(call.getString("sourceFile"));
        String destinationPath = getFilePathFromUri(call.getString("destinationPath"));

        if (sourceFile == null || destinationPath == null) {
            call.reject("Source file and destination path are required");
            return;
        }

        try {
            File zipFile = new File(sourceFile);
            if (!zipFile.exists()) {
                call.reject("Source file does not exist");
                return;
            }

            File destDir = new File(destinationPath);
            byte[] buffer = new byte[8192]; // Increased buffer size

            // First pass: validate entry names and calculate total uncompressed size.
            // Nothing is written until every entry has been validated.
            long totalSize = 0;
            int entryCount = 0;
            try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile)))) {
                ZipEntry ze;
                while ((ze = zis.getNextEntry()) != null) {
                    resolveEntry(destDir, ze);
                    entryCount++;
                    // The size may be stored after the entry's data, so it is only known once the entry is closed
                    zis.closeEntry();
                    if (!ze.isDirectory() && ze.getSize() > 0) {
                        totalSize += ze.getSize();
                    }
                }
            }
            verifyEntryCount(zipFile, entryCount);

            if (!destDir.exists() && !destDir.mkdirs()) {
                call.reject("Could not create destination directory");
                return;
            }

            // Second pass: actual extraction
            long processedSize = 0;
            try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile)))) {
                ZipEntry ze;
                while ((ze = zis.getNextEntry()) != null) {
                    File newFile = resolveEntry(destDir, ze);

                    if (ze.isDirectory()) {
                        newFile.mkdirs();
                        continue;
                    }

                    new File(newFile.getParent()).mkdirs();
                    try (FileOutputStream fos = new FileOutputStream(newFile)) {
                        int count;
                        while ((count = zis.read(buffer)) != -1) {
                            fos.write(buffer, 0, count);
                            processedSize += count;

                            // Notify progress
                            JSObject progress = new JSObject();
                            progress.put("loaded", processedSize);
                            progress.put("total", totalSize);
                            notifyListeners("zipProgress", progress);
                        }
                    }
                    zis.closeEntry();
                }
            }

            // Final progress update
            JSObject finalProgress = new JSObject();
            finalProgress.put("loaded", totalSize);
            finalProgress.put("total", totalSize);
            notifyListeners("zipProgress", finalProgress);

            call.resolve();

        } catch (IOException e) {
            Log.e(TAG, "Error unzipping file", e);
            call.reject("Error unzipping file: " + e.getMessage());
        }
    }

    private void addDirectoryToZip(File directory, String parentPath, File destinationFile, ZipOutputStream zos, byte[] buffer) throws IOException {
        File[] files = directory.listFiles();
        if (files != null) {
            for (File file : files) {
                String path = parentPath.isEmpty() ? file.getName() : parentPath + "/" + file.getName();
                if (file.isDirectory()) {
                    addDirectoryToZip(file, path, destinationFile, zos, buffer);
                } else if (!file.getCanonicalFile().equals(destinationFile)) {
                    // 出力先のZIPファイル自身を含めると、書き込んだ分を読み続けて終わらなくなる
                    addToZip(file, path, zos, buffer);
                }
            }
        }
    }
} 