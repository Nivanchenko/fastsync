package io.github.fastsync.edt.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import io.github.fastsync.edt.upload.FullExportCache;

public class FullExportCacheTest
{
    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();

    private final FullExportCache cache = new FullExportCache();
    private Path project;
    private Path xml;
    private Path module;
    private String before;
    private String out;
    private static final String VERSION = "8.3.27";

    @Before
    public void setUp() throws Exception
    {
        project = temp.newFolder("project").toPath();
        xml = temp.newFolder("xml").toPath();
        module = Files.writeString(project.resolve("Модуль.bsl"), "// A");
        Files.writeString(xml.resolve("Configuration.xml"), "<Test/>");
        Files.writeString(xml.resolve("Module.bsl"), "// A");
        before = digest(project);
        out = cache.validate(project, before, xml, () -> false).get();
        assertNotNull(out);
    }

    private static String digest(Path root)
    {
        return FullExportCache.digest(root, () -> false);
    }

    @After
    public void stop()
    {
        cache.close();
    }

    private void publish()
    {
        assertTrue(cache.publish(project, VERSION, before, out, xml));
        assertFalse(Files.exists(xml));
    }

    @Test
    public void consumesOnceAndRetainsEveryByte() throws Exception
    {
        publish();
        assertEquals(out, cache.reuse(project, VERSION, before, xml, () -> false));
        assertEquals(out, digest(xml));
        assertEquals("// A", Files.readString(xml.resolve("Module.bsl")));
        assertNull(cache.reuse(project, VERSION, before, temp.getRoot().toPath().resolve("other"), () -> false));
    }

    @Test
    public void repeatedHitsKeepTheOriginalDigest() throws Exception
    {
        publish();
        String verified = cache.reuse(project, VERSION, before, xml, () -> false);
        assertEquals(out, verified);
        Files.writeString(xml.resolve("Module.bsl"), "// changed during import");
        assertTrue(cache.publish(project, VERSION, before, verified, xml));
        assertNull(cache.reuse(project, VERSION, before, xml, () -> false));
    }

    @Test
    public void sameLengthAndTimestampEditMustMiss() throws Exception
    {
        publish();
        FileTime timestamp = Files.getLastModifiedTime(module);
        Files.writeString(module, "// B");
        Files.setLastModifiedTime(module, timestamp);
        assertNotEquals(before, digest(project));
        assertNull(cache.reuse(project, VERSION, digest(project), xml, () -> false));
    }

    @Test
    public void filenamesAndSettingsMatter() throws Exception
    {
        Path renamed = Files.move(module, project.resolve("Renamed.bsl"));
        assertNotEquals(before, digest(project));
        Files.move(renamed, module);
        Path added = Files.writeString(project.resolve(".project"), "settings");
        assertNotEquals(before, digest(project));
        Files.delete(added);
        assertEquals(before, digest(project));
    }

    @Test
    public void rejectWrongVersion()
    {
        publish();
        assertNull(cache.reuse(project, "8.3.26", before, xml, () -> false));
    }

    @Test
    public void rejectOtherProject() throws Exception
    {
        publish();
        assertNull(cache.reuse(temp.newFolder("copy").toPath(), VERSION, before, xml, () -> false));
    }

    @Test
    public void damagedXmlRebuiltInsteadOfLoaded() throws Exception
    {
        Files.writeString(xml.resolve("Module.bsl"), "// B");
        publish();
        assertNull(cache.reuse(project, VERSION, before, xml, () -> false));
        assertFalse(Files.exists(xml));
    }

    @Test
    public void missingRootXmlAndMidExportChangesPreventPublication() throws Exception
    {
        Files.writeString(module, "// B");
        assertNull(cache.validate(project, before, xml, () -> false).get());
        Files.delete(xml.resolve("Configuration.xml"));
        assertNull(cache.validate(project, digest(project), xml, () -> false).get());
    }

    @Test
    public void cancellationNeverReturnsAPartialSnapshot()
    {
        assertNull(FullExportCache.digest(project, () -> true));
        publish();
        assertNull(cache.reuse(project, VERSION, before, xml, () -> true));
        assertFalse(Files.exists(xml));
    }

    @Test
    public void noLinksToOutsideFiles() throws Exception
    {
        org.junit.Assume.assumeTrue(project.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Files.createSymbolicLink(project.resolve("outside"), xml);
        assertNull(digest(project));
        Files.delete(project.resolve("outside"));
    }

    @Test
    public void closedSessionDoesNotReuseExports()
    {
        publish();
        cache.close();
        assertNull(cache.reuse(project, VERSION, before, xml, () -> false));
    }
}
