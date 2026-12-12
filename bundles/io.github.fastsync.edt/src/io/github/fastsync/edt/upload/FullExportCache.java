package io.github.fastsync.edt.upload;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BooleanSupplier;

import org.eclipse.core.runtime.IStatus;

import io.github.fastsync.edt.Activator;
import io.github.fastsync.edt.Messages;

/** One verified full XML export per EDT session. Never cache server data or credentials. */
public final class FullExportCache implements AutoCloseable
{
    private record Entry(Path project, String version, String sources, String output, Path directory) {}
    private final ExecutorService worker = Executors.newSingleThreadExecutor(
        Thread.ofPlatform().daemon().name("FastSync XML").factory()); //$NON-NLS-1$
    private Entry entry;
    private boolean closed;

    /** Consume the entry. Only a successful upload may publish the original XML digest again. */
    public synchronized String reuse(Path project, String version, String sources, Path xml,
        BooleanSupplier cancelled)
    {
        if (closed || entry == null || sources == null || cancelled.getAsBoolean())
        {
            return null;
        }
        Entry previous = entry;
        entry = null;
        try
        {
            Path files = previous.directory.resolve("xml"); //$NON-NLS-1$
            if (previous.project.equals(project) && previous.version.equals(version)
                && previous.sources.equals(sources) && previous.output.equals(digest(files, cancelled))
                && !cancelled.getAsBoolean())
            {
                Files.move(files, xml, StandardCopyOption.ATOMIC_MOVE);
                return previous.output;
            }
            return null;
        }
        catch (IOException | SecurityException e)
        {
            return null;
        }
        finally
        {
            discard(previous.directory);
        }
    }

    /** Check the snapshot while ibcmd is running. An unstable export remains a one-off. */
    public synchronized CompletableFuture<String> validate(Path project, String sources, Path xml,
        BooleanSupplier cancelled)
    {
        if (closed || sources == null || !Files.isRegularFile(xml.resolve("Configuration.xml"), LinkOption.NOFOLLOW_LINKS))
        {
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.supplyAsync(() ->
            sources.equals(digest(project, cancelled)) ? digest(xml, cancelled) : null, worker);
    }

    public synchronized boolean publish(Path project, String version, String sources, String output, Path xml)
    {
        if (closed || sources == null || output == null)
        {
            return false;
        }
        Path directory = null;
        try
        {
            directory = Files.createTempDirectory("fastsync-cache-"); //$NON-NLS-1$
            Files.move(xml, directory.resolve("xml"), StandardCopyOption.ATOMIC_MOVE); //$NON-NLS-1$
            if (entry != null)
            {
                discard(entry.directory);
            }
            entry = new Entry(project, version, sources, output, directory);
            return true;
        }
        catch (IOException | SecurityException e)
        {
            discard(directory);
            return false;
        }
    }

    /** Hash paths and bytes, including settings. Never trust timestamps, symlinks or incomplete reads. */
    public static String digest(Path root, BooleanSupplier cancelled)
    {
        if (cancelled.getAsBoolean())
        {
            return null;
        }
        int threads = Math.min(6, Runtime.getRuntime().availableProcessors());
        try (ForkJoinPool pool = new ForkJoinPool(threads))
        {
            List<Path> files = new ArrayList<>();
            Files.walkFileTree(root, new SimpleFileVisitor<>()
            {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException
                {
                    if (!attributes.isRegularFile() || cancelled.getAsBoolean())
                    {
                        throw new IOException();
                    }
                    files.add(file);
                    return FileVisitResult.CONTINUE;
                }
            });
            if (files.isEmpty() || cancelled.getAsBoolean())
            {
                return null;
            }
            files.sort(null);
            ThreadLocal<byte[]> buffers = ThreadLocal.withInitial(() -> new byte[65536]);
            var hashes = pool.submit(() -> files.parallelStream()
                .map(file -> fileDigest(file, buffers.get(), cancelled)).toList()).join();
            MessageDigest sha = MessageDigest.getInstance("SHA-256"); //$NON-NLS-1$
            for (int i = 0; i < files.size(); i++)
            {
                sha.update(root.relativize(files.get(i)).toString().getBytes(StandardCharsets.UTF_8));
                sha.update((byte)0);
                sha.update(hashes.get(i));
            }
            return cancelled.getAsBoolean() ? null : HexFormat.of().formatHex(sha.digest());
        }
        catch (IOException | NoSuchAlgorithmException | RuntimeException e)
        {
            return null;
        }
    }

    private static byte[] fileDigest(Path file, byte[] buffer, BooleanSupplier cancelled)
    {
        try (InputStream stream = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS))
        {
            MessageDigest sha = MessageDigest.getInstance("SHA-256"); //$NON-NLS-1$
            for (int n; (n = stream.read(buffer)) >= 0;)
            {
                if (cancelled.getAsBoolean())
                {
                    throw new IOException();
                }
                sha.update(buffer, 0, n);
            }
            return sha.digest();
        }
        catch (IOException e)
        {
            throw new UncheckedIOException(e);
        }
        catch (NoSuchAlgorithmException e)
        {
            throw new IllegalStateException(e);
        }
    }

    void discard(Path directory)
    {
        if (directory == null)
        {
            return;
        }
        try
        {
            worker.execute(() -> delete(directory));
        }
        catch (RejectedExecutionException stopped)
        {
            delete(directory);
        }
    }

    static void delete(Path directory)
    {
        if (directory == null)
        {
            return;
        }
        try
        {
            Files.walkFileTree(directory, new SimpleFileVisitor<>()
            {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException
                {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException
                {
                    Files.deleteIfExists(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        catch (IOException | SecurityException e)
        {
            Activator.log(IStatus.WARNING, Messages.get("log.cleanupFailed", directory), e); //$NON-NLS-1$
        }
    }

    @Override
    public synchronized void close()
    {
        closed = true;
        if (entry != null)
        {
            discard(entry.directory);
            entry = null;
        }
        worker.close();
    }
}
