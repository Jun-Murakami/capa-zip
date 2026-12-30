package com.getcursor.plugins.zip;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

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
