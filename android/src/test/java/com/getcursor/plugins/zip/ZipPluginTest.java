package com.getcursor.plugins.zip;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.MockedStatic;

public class ZipPluginTest {

    @Rule
    public TemporaryFolder testFolder = new TemporaryFolder();

    private ZipPlugin zipPlugin;

    @Before
    public void setUp() {
        zipPlugin = new ZipPlugin();
    }

    private PluginCall createCall(String sourceKey, File source, File destination) {
        PluginCall call = mock(PluginCall.class);
        when(call.getString(sourceKey)).thenReturn(source.getAbsolutePath());
        when(call.getString("destinationPath")).thenReturn(destination.getAbsolutePath());
        return call;
    }

    @Test
    public void testZipAndUnzip() throws IOException {
        // テストファイルの作成(サブディレクトリを含む)
        File sourceDir = testFolder.newFolder("source");
        File subDir = new File(sourceDir, "sub");
        assertTrue(subDir.mkdirs());
        byte[] content = "Hello, Zip Test!".getBytes(StandardCharsets.UTF_8);
        byte[] nestedContent = "Nested file".getBytes(StandardCharsets.UTF_8);
        Files.write(new File(sourceDir, "test.txt").toPath(), content);
        Files.write(new File(subDir, "nested.txt").toPath(), nestedContent);

        File zipFile = new File(testFolder.getRoot(), "test.zip");
        File extractDir = new File(testFolder.getRoot(), "extracted");

        // 圧縮テスト
        PluginCall zipCall = createCall("sourcePath", sourceDir, zipFile);
        zipPlugin.zip(zipCall);
        verify(zipCall).resolve(any(JSObject.class));
        verify(zipCall, never()).reject(anyString());
        assertTrue("Zip file should exist", zipFile.exists());

        // 解凍テスト
        PluginCall unzipCall = createCall("sourceFile", zipFile, extractDir);
        zipPlugin.unzip(unzipCall);
        verify(unzipCall).resolve();
        verify(unzipCall, never()).reject(anyString());
        assertEquals("Hello, Zip Test!", read(new File(extractDir, "test.txt")));
        assertEquals("Nested file", read(new File(extractDir, "sub/nested.txt")));
    }

    @Test
    public void testZipWithInvalidSource() {
        File nonExistentFile = new File(testFolder.getRoot(), "nonexistent.txt");
        File zipFile = new File(testFolder.getRoot(), "error.zip");

        PluginCall call = createCall("sourcePath", nonExistentFile, zipFile);
        zipPlugin.zip(call);
        verify(call).reject("Source path does not exist");
    }

    @Test
    public void testZipRejectsSameSourceAndDestination() throws IOException {
        File file = testFolder.newFile("same.txt");
        Files.write(file.toPath(), "original".getBytes(StandardCharsets.UTF_8));
        // 表記が違っても同じファイルを指すパス
        File alias = new File(testFolder.newFolder("sub"), "../same.txt");

        for (File destination : new File[] { file, alias }) {
            PluginCall call = createCall("sourcePath", file, destination);
            zipPlugin.zip(call);
            verify(call).reject("Source path and destination path must be different");
            verify(call, never()).resolve(any(JSObject.class));
            assertEquals("original", read(file));
        }
    }

    @Test
    public void testZipRejectsNonStringFiles() throws IOException {
        File sourceDir = testFolder.newFolder("source");
        Files.write(new File(sourceDir, "test.txt").toPath(), "content".getBytes(StandardCharsets.UTF_8));
        File zipFile = new File(testFolder.getRoot(), "test.zip");

        for (Object invalid : new Object[] { 1, JSONObject.NULL }) {
            JSArray files = new JSArray();
            files.put("test.txt");
            files.put(invalid);
            PluginCall call = createCall("sourcePath", sourceDir, zipFile);
            when(call.getArray("files")).thenReturn(files);

            zipPlugin.zip(call);
            verify(call).reject("Error parsing files array: all elements must be strings");
            verify(call, never()).resolve(any(JSObject.class));
            assertFalse("Zip file should not be created", zipFile.exists());
        }
    }

    @Test
    public void testZipOnlySpecifiedFiles() throws IOException {
        File sourceDir = testFolder.newFolder("source");
        assertTrue(new File(sourceDir, "sub").mkdirs());
        for (String name : new String[] { "a.txt", "b.txt", "sub/c.txt" }) {
            Files.write(new File(sourceDir, name).toPath(), name.getBytes(StandardCharsets.UTF_8));
        }
        File zipFile = new File(testFolder.getRoot(), "test.zip");
        JSArray files = new JSArray();
        files.put("a.txt");
        files.put("sub/c.txt");
        files.put("missing.txt");

        PluginCall call = createCall("sourcePath", sourceDir, zipFile);
        when(call.getArray("files")).thenReturn(files);
        zipPlugin.zip(call);
        verify(call).resolve(any(JSObject.class));
        assertEquals(Arrays.asList("a.txt", "sub/c.txt"), entryNames(zipFile));
    }

    @Test(timeout = 10000)
    public void testZipSkipsOutputInsideSource() throws IOException {
        File sourceDir = testFolder.newFolder("source");
        assertTrue(new File(sourceDir, "sub").mkdirs());
        // 出力先を先に開くので、書き込みバッファを超える圧縮の効かないデータがないと再現しない
        byte[] data = new byte[1000000];
        new Random(1).nextBytes(data);
        Files.write(new File(sourceDir, "a.bin").toPath(), data);
        File zipFile = new File(sourceDir, "sub/z.zip");

        // 2回目は前回のZIPファイルが残っている状態
        for (int i = 0; i < 2; i++) {
            PluginCall call = createCall("sourcePath", sourceDir, new File(sourceDir, "sub/../sub/z.zip"));
            zipPlugin.zip(call);
            verify(call).resolve(any(JSObject.class));
            assertEquals(Collections.singletonList("a.bin"), entryNames(zipFile));
        }

        JSArray files = new JSArray();
        files.put("a.bin");
        files.put("sub/z.zip");
        PluginCall call = createCall("sourcePath", sourceDir, zipFile);
        when(call.getArray("files")).thenReturn(files);
        zipPlugin.zip(call);
        verify(call).resolve(any(JSObject.class));
        assertEquals(Collections.singletonList("a.bin"), entryNames(zipFile));
    }

    @Test
    public void testUnzipRejectsCorruptedZip() throws IOException {
        byte[] valid = Files.readAllBytes(createZip("a.txt", "b.txt").toPath());
        // 2つ目のエントリのヘッダーが壊れたZIP
        byte[] damaged = valid.clone();
        int secondHeader = new String(valid, StandardCharsets.ISO_8859_1).indexOf("PK\u0003\u0004", 1);
        assertTrue(secondHeader > 0);
        damaged[secondHeader] = 0;
        byte[][] corrupted = {
            "not a zip".getBytes(StandardCharsets.UTF_8),
            new byte[0],
            damaged,
            Arrays.copyOf(valid, valid.length - 30)
        };

        for (int i = 0; i < corrupted.length; i++) {
            File zipFile = testFolder.newFile();
            Files.write(zipFile.toPath(), corrupted[i]);
            File extractDir = new File(testFolder.getRoot(), "extract");

            PluginCall call = createCall("sourceFile", zipFile, extractDir);
            zipPlugin.unzip(call);
            verify(call).reject(startsWith("Error unzipping file: "));
            verify(call, never()).resolve();
            assertFalse("Nothing should be written for case " + i, extractDir.exists());
        }
    }

    @Test
    public void testUnzipAllowsEmptyZip() throws IOException {
        PluginCall call = createCall("sourceFile", createZip(), new File(testFolder.getRoot(), "extract"));
        zipPlugin.unzip(call);
        verify(call).resolve();
        verify(call, never()).reject(anyString());
    }

    @Test
    public void testUnzipWithInvalidZipFile() {
        File invalidZip = new File(testFolder.getRoot(), "invalid.zip");
        File extractDir = new File(testFolder.getRoot(), "extract");

        PluginCall call = createCall("sourceFile", invalidZip, extractDir);
        zipPlugin.unzip(call);
        verify(call).reject("Source file does not exist");
    }

    @Test
    public void testUnzipRejectsEntriesOutsideDestination() throws IOException {
        File parentDir = testFolder.newFolder("parent");
        File extractDir = new File(parentDir, "extract");
        // 親ディレクトリへのファイル、ディレクトリ、展開先と前方一致する名前の兄弟ディレクトリ
        String[] maliciousNames = { "../evil.txt", "../evil/", "../extract-evil/evil.txt" };

        for (String name : maliciousNames) {
            File zipFile = createZip("ok.txt", name);

            PluginCall call = createCall("sourceFile", zipFile, extractDir);
            zipPlugin.unzip(call);
            verify(call).reject(contains(name));
            verify(call, never()).resolve();
            // 展開先の外にも中にも(先行する正常なエントリも含めて)何も書かれていないこと
            assertArrayEquals("Nothing should be written for " + name, new String[0], parentDir.list());
        }
    }

    @Test
    public void testUnzipAllowsEntriesResolvingInsideDestination() throws IOException {
        File zipFile = createZip("./", "sub/../inside.txt");
        File extractDir = new File(testFolder.getRoot(), "extract");

        PluginCall call = createCall("sourceFile", zipFile, extractDir);
        zipPlugin.unzip(call);
        verify(call).resolve();
        verify(call, never()).reject(anyString());
        assertEquals("content", read(new File(extractDir, "inside.txt")));
    }

    @Test
    public void testUnzipReportsActualTotalSize() throws IOException {
        // zip() が作るzipでは、サイズはエントリを読み終えるまで分からない
        File sourceDir = testFolder.newFolder("source");
        Files.write(new File(sourceDir, "large.bin").toPath(), new byte[20000]);
        Files.write(new File(sourceDir, "small.bin").toPath(), new byte[1000]);
        File zipFile = new File(testFolder.getRoot(), "test.zip");
        zipPlugin.zip(createCall("sourcePath", sourceDir, zipFile));

        List<JSObject> events = new ArrayList<>();
        ZipPlugin plugin = new ZipPlugin() {
            @Override
            protected void notifyListeners(String eventName, JSObject data) {
                assertEquals("zipProgress", eventName);
                events.add(data);
            }
        };
        PluginCall call = createCall("sourceFile", zipFile, new File(testFolder.getRoot(), "extract"));
        plugin.unzip(call);
        verify(call).resolve();

        assertTrue("Progress should be reported", events.size() > 1);
        for (JSObject event : events) {
            assertEquals(21000L, event.optLong("total"));
        }
        assertEquals(21000L, events.get(events.size() - 1).optLong("loaded"));
    }

    @Test
    public void testContentUriDisplayNameCannotEscapeCache() throws IOException {
        File cacheDir = testFolder.newFolder("app", "cache");
        File existingFile = new File(testFolder.newFolder("app", "files"), "existing.txt");
        Files.write(existingFile.toPath(), "original".getBytes(StandardCharsets.UTF_8));

        List<String> entryNames = zipFromContentUri(cacheDir, 0, "../files/existing.txt");

        assertEquals("original", read(existingFile));
        assertEquals("content", read(new File(cacheDir, "existing.txt")));
        assertEquals(Collections.singletonList("existing.txt"), entryNames);
    }

    @Test
    public void testContentUriDisplayNameBecomesEntryName() throws IOException {
        File cacheDir = testFolder.newFolder("cache");
        assertEquals(Collections.singletonList("photo.jpg"), zipFromContentUri(cacheDir, 0, "photo.jpg"));

        // ファイル名として使えない表示名、null、DISPLAY_NAME列なしの場合は既定の名前になる
        List<String> fallback = Collections.singletonList("file");
        assertEquals(fallback, zipFromContentUri(cacheDir, 0, ".."));
        assertEquals(fallback, zipFromContentUri(cacheDir, 0, ""));
        assertEquals(fallback, zipFromContentUri(cacheDir, 0, null));
        assertEquals(fallback, zipFromContentUri(cacheDir, -1, null));
    }

    /** Zips a content URI whose provider reports the given display name, and returns the zip's entry names. */
    private List<String> zipFromContentUri(File cacheDir, int nameColumn, String displayName) throws IOException {
        String uriString = "content://provider/1";
        Uri uri = mock(Uri.class);
        when(uri.getScheme()).thenReturn("content");

        Cursor cursor = mock(Cursor.class);
        when(cursor.moveToFirst()).thenReturn(true);
        when(cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)).thenReturn(nameColumn);
        when(cursor.getString(0)).thenReturn(displayName);
        when(cursor.getString(-1)).thenThrow(new IllegalArgumentException("Invalid column index"));

        ContentResolver resolver = mock(ContentResolver.class);
        when(resolver.query(uri, null, null, null, null)).thenReturn(cursor);
        when(resolver.openInputStream(uri)).thenReturn(new ByteArrayInputStream("content".getBytes(StandardCharsets.UTF_8)));

        Context context = mock(Context.class);
        when(context.getContentResolver()).thenReturn(resolver);
        when(context.getCacheDir()).thenReturn(cacheDir);
        ZipPlugin plugin = new ZipPlugin() {
            @Override
            public Context getContext() {
                return context;
            }
        };

        File zipFile = testFolder.newFile();
        PluginCall call = mock(PluginCall.class);
        when(call.getString("sourcePath")).thenReturn(uriString);
        when(call.getString("destinationPath")).thenReturn(zipFile.getAbsolutePath());
        try (MockedStatic<Uri> uriStatic = mockStatic(Uri.class)) {
            uriStatic.when(() -> Uri.parse(uriString)).thenReturn(uri);
            plugin.zip(call);
        }
        verify(call, never()).reject(anyString());
        return entryNames(zipFile);
    }

    private static List<String> entryNames(File zipFile) throws IOException {
        List<String> entryNames = new ArrayList<>();
        try (ZipFile zip = new ZipFile(zipFile)) {
            Collections.list(zip.entries()).forEach(entry -> entryNames.add(entry.getName()));
        }
        return entryNames;
    }

    private File createZip(String... entryNames) throws IOException {
        File zipFile = testFolder.newFile();
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipFile))) {
            for (String name : entryNames) {
                zos.putNextEntry(new ZipEntry(name));
                if (!name.endsWith("/")) {
                    zos.write("content".getBytes(StandardCharsets.UTF_8));
                }
                zos.closeEntry();
            }
        }
        return zipFile;
    }

    private static String read(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }
}
