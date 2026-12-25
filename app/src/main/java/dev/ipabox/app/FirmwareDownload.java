// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.os.Environment;
import android.util.Log;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Fetches required iOS runtime members from Apple's CDN via parallel HTTP byte ranges.
 */
final class FirmwareDownload {
    private static final String TAG = "IpaBox";

    enum Phase { IDLE, CONNECTING, DOWNLOADING, WAITING, VERIFYING, PAUSED, DONE, FAILED }

    static final class Status {
        volatile Phase phase = Phase.IDLE;
        volatile long done;
        volatile double speed;
        volatile int retryIn;
        volatile String error;
        volatile boolean noSpace;
    }

    static final Status status = new Status();

    private static final int CONNECTIONS = 6;
    private static final long CHUNK = 32L << 20;

    private final Context context;
    private final ContainerDevice device;
    private volatile boolean stopped;
    private final Set<HttpURLConnection> connections = Collections.synchronizedSet(new HashSet<>());
    private String etag;

    FirmwareDownload(Context c) {
        context = c.getApplicationContext();
        device = ContainerDevice.current(context);
    }

    static long total(Context c) {
        return ContainerDevice.current(c).downloadTotal();
    }

    /** Firmware lives on the SD card under {@code /sdcard/ipabox[/pad]/firmware}. */
    static File dir(Context c) {
        File base = new File(Environment.getExternalStorageDirectory(), "ipabox");
        if (ContainerDevice.current(c).isPad()) base = new File(base, "pad");
        return new File(base, "firmware");
    }

    static File file(Context c, String member) {
        return new File(dir(c), member.substring(member.lastIndexOf('/') + 1));
    }

    /**
     * Reuse firmware already on the device instead of downloading again:
     * complete members left in the pre-SD-card internal directory
     * ({@code files[/pad]/firmware}), or a full .ipsw dropped into
     * {@link #dir(Context)} whose required members are extracted locally.
     * Returns {@link #downloaded(Context)} after adopting what was found.
     */
    static boolean adoptLocal(Context c) {
        if (downloaded(c)) return true;
        ContainerDevice d = ContainerDevice.current(c);
        File legacy = new File(Kernel.home(c), "firmware");
        dir(c).mkdirs();
        for (int i = 0; i < d.members.length; i++) {
            File dst = file(c, d.members[i]);
            if (dst.isFile() && dst.length() == d.fileSizes[i]) continue;
            File src = new File(legacy, d.members[i].substring(d.members[i].lastIndexOf('/') + 1));
            if (src.isFile() && src.length() == d.fileSizes[i]) {
                try (InputStream in = new FileInputStream(src);
                     OutputStream out = new FileOutputStream(dst)) {
                    in.transferTo(out);
                } catch (IOException e) {
                    Log.w(TAG, "cannot adopt legacy firmware " + src, e);
                }
            }
        }
        if (downloaded(c)) return true;
        String base = d.ipswUrl.substring(d.ipswUrl.lastIndexOf('/') + 1);
        File local = new File(dir(c), base);
        if (local.isFile() && local.length() == d.ipswSize) {
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(local)) {
                for (int i = 0; i < d.members.length; i++) {
                    File dst = file(c, d.members[i]);
                    if (dst.isFile() && dst.length() == d.fileSizes[i]) continue;
                    java.util.zip.ZipEntry e = zip.getEntry(d.members[i]);
                    if (e == null) throw new IOException("local IPSW lacks " + d.members[i]);
                    try (InputStream in = zip.getInputStream(e);
                         OutputStream out = new FileOutputStream(dst)) {
                        in.transferTo(out);
                    }
                    if (dst.length() != d.fileSizes[i])
                        throw new IOException("local IPSW member size mismatch: " + d.members[i]);
                }
            } catch (IOException e) {
                Log.w(TAG, "cannot extract members from local IPSW " + local, e);
            }
        }
        return downloaded(c);
    }

    private static File part(Context c, String member) {
        return new File(file(c, member).getPath() + ".part");
    }

    private static File chunks(Context c, String member) {
        return new File(file(c, member).getPath() + ".part.chunks");
    }

    private static long chunkSize(long size, int i) {
        return Math.min(size, (i + 1) * CHUNK) - i * CHUNK;
    }

    private static long[] chunksGot(Context c, String member, long size) {
        File part = part(c, member), list = chunks(c, member);
        long[] got = new long[(int) ((size + CHUNK - 1) / CHUNK)];
        if (!part.exists()) return got;
        long have = part.length();
        if (have > size) return got;
        if (!list.exists()) {
            for (int i = 0; i < got.length; i++) got[i] = Math.max(0, Math.min(chunkSize(size, i), have - i * CHUNK));
            return got;
        }
        try {
            byte[] raw = readAll(list);
            int end = raw.length;
            while (end > 0 && raw[end - 1] != '\n') end--;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(
                    new ByteArrayInputStream(raw, 0, end), StandardCharsets.US_ASCII))) {
                for (String line; (line = r.readLine()) != null; ) {
                    try {
                        int plus = line.indexOf('+');
                        int i = Integer.parseInt((plus < 0 ? line : line.substring(0, plus)).trim());
                        if (i < 0 || i >= got.length) continue;
                        long n = plus < 0 ? chunkSize(size, i) : Long.parseLong(line.substring(plus + 1).trim());
                        if (n >= 0 && n <= chunkSize(size, i)) {
                            // A progress record cannot vouch for bytes past the end of a truncated part.
                            got[i] = Math.max(got[i], Math.min(n, have - i * CHUNK));
                        }
                    } catch (NumberFormatException ignored) { }
                }
            }
        } catch (IOException e) {
            Log.w(TAG, "cannot read " + list, e);
        }
        return got;
    }

    private static long bytes(long[] got) {
        long n = 0;
        for (long g : got) n += g;
        return n;
    }

    private static boolean complete(File f, long size) {
        return f.isFile() && f.length() == size;
    }

    static boolean downloaded(Context c) {
        ContainerDevice d = ContainerDevice.current(c);
        for (int i = 0; i < d.members.length; i++) {
            if (!complete(file(c, d.members[i]), d.fileSizes[i])) return false;
        }
        return true;
    }

    static long have(Context c) {
        ContainerDevice d = ContainerDevice.current(c);
        long n = 0;
        for (int i = 0; i < d.members.length; i++) {
            String m = d.members[i];
            n += complete(file(c, m), d.fileSizes[i]) ? d.sizes[i] : bytes(chunksGot(c, m, d.sizes[i]));
        }
        return n;
    }

    static void delete(Context c) {
        for (String m : ContainerDevice.current(c).members) {
            file(c, m).delete();
            part(c, m).delete();
            chunks(c, m).delete();
        }
        status.phase = Phase.IDLE;
        status.done = 0;
    }

    private static long sizeOf(ContainerDevice d, String member) {
        for (int i = 0; i < d.members.length; i++) if (d.members[i].equals(member)) return d.sizes[i];
        throw new IllegalArgumentException(member);
    }

    void stop() {
        stopped = true;
        disconnectAll();
    }

    private void disconnectAll() {
        HttpURLConnection[] open;
        synchronized (connections) {
            open = connections.toArray(new HttpURLConnection[0]);
        }
        for (HttpURLConnection c : open) c.disconnect();
    }

    private static synchronized void addDone(long n) {
        status.done += n;
    }

    private static final class Stopped extends IOException { }

    private static final class Failed extends IOException {
        final boolean noSpace;

        Failed(String why, boolean noSpace) {
            super(why);
            this.noSpace = noSpace;
        }
    }

    void run() {
        status.error = null;
        status.noSpace = false;
        status.speed = 0;
        status.done = have(context);
        int wait = 2;
        while (true) {
            status.phase = Phase.CONNECTING;
            status.done = have(context);
            try {
                dir(context).mkdirs();
                List<Member> plan = plan();
                for (Member m : plan) {
                    if (complete(file(context, m.name), m.size)) continue;
                    fetch(m);
                    wait = 2;
                }
                status.phase = Phase.DONE;
                return;
            } catch (Stopped e) {
                status.phase = Phase.PAUSED;
                return;
            } catch (Failed e) {
                Log.e(TAG, "firmware download failed", e);
                status.error = e.getMessage();
                status.noSpace = e.noSpace;
                status.phase = Phase.FAILED;
                return;
            } catch (IOException e) {
                if (stopped) {
                    status.phase = Phase.PAUSED;
                    return;
                }
                if (isNoSpace(e)) {
                    status.error = e.getMessage();
                    status.noSpace = true;
                    status.phase = Phase.FAILED;
                    return;
                }
                status.speed = 0;
                status.phase = Phase.WAITING;
                for (int s = wait; s > 0 && !stopped; s--) {
                    status.retryIn = s;
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException x) {
                        stop();
                    }
                }
                if (stopped) {
                    status.phase = Phase.PAUSED;
                    return;
                }
                wait = Math.min(wait * 2, 30);
            }
        }
    }

    private static boolean isNoSpace(IOException e) {
        String m = String.valueOf(e.getMessage());
        return m.contains("ENOSPC") || m.contains("No space left");
    }

    private static final class Member {
        String name;
        int method;
        long crc, size, compressedSize, header;
        long data;
    }

    private List<Member> plan() throws IOException {
        etag = null;
        long tailFrom = FirmwareRange.tailStart(device.ipswSize, 65536);
        byte[] tail = get(tailFrom, (int) (device.ipswSize - tailFrom));
        ByteBuffer b = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN);
        int eocd = -1;
        for (int i = tail.length - 22; i >= 0; i--)
            if (b.getInt(i) == 0x06054b50) { eocd = i; break; }
        if (eocd < 0) throw new Failed("not a zip archive", false);
        long cdSize = b.getInt(eocd + 12) & 0xffffffffL, cdOffset = b.getInt(eocd + 16) & 0xffffffffL;
        if (cdOffset == 0xffffffffL || cdSize == 0xffffffffL) {
            int loc = eocd - 20;
            if (loc < 0 || b.getInt(loc) != 0x07064b50) throw new Failed("no ZIP64 end record", false);
            long z = b.getLong(loc + 8);
            byte[] rec = get(z, 56);
            ByteBuffer r = ByteBuffer.wrap(rec).order(ByteOrder.LITTLE_ENDIAN);
            if (r.getInt(0) != 0x06064b50) throw new Failed("bad ZIP64 end record", false);
            cdSize = r.getLong(40);
            cdOffset = r.getLong(48);
        }
        if (cdSize <= 0 || cdSize > (16 << 20)) throw new Failed("central directory of " + cdSize + " bytes", false);
        List<Member> plan = members(device, get(cdOffset, (int) cdSize));
        Collections.sort(plan, (x, y) -> Long.compare(x.compressedSize, y.compressedSize));
        for (Member m : plan) {
            ByteBuffer h = ByteBuffer.wrap(get(m.header, 30)).order(ByteOrder.LITTLE_ENDIAN);
            if (h.getInt(0) != 0x04034b50) throw new Failed("bad local header of " + m.name, false);
            m.data = m.header + 30 + (h.getShort(26) & 0xffff) + (h.getShort(28) & 0xffff);
            if (m.data > cdOffset - m.compressedSize) throw new Failed("bad data range of " + m.name, false);
        }
        return plan;
    }

    /** Read each required member once. An entry's variable fields must fit inside the directory. */
    static List<Member> members(ContainerDevice device, byte[] directory) throws IOException {
        ByteBuffer cd = ByteBuffer.wrap(directory).order(ByteOrder.LITTLE_ENDIAN);
        List<Member> plan = new ArrayList<>();
        Set<String> found = new HashSet<>();
        for (int p = 0; p + 46 <= cd.limit() && cd.getInt(p) == 0x02014b50; ) {
            Member m = new Member();
            m.method = cd.getShort(p + 10) & 0xffff;
            m.crc = cd.getInt(p + 16) & 0xffffffffL;
            m.compressedSize = cd.getInt(p + 20) & 0xffffffffL;
            m.size = cd.getInt(p + 24) & 0xffffffffL;
            int nameLen = cd.getShort(p + 28) & 0xffff, extraLen = cd.getShort(p + 30) & 0xffff,
                    commentLen = cd.getShort(p + 32) & 0xffff;
            m.header = cd.getInt(p + 42) & 0xffffffffL;
            int extra = p + 46 + nameLen, end = extra + extraLen;
            if (end + commentLen > cd.limit()) throw new Failed("short central directory entry", false);
            m.name = new String(directory, p + 46, nameLen, StandardCharsets.UTF_8);
            for (int e = extra; e + 4 <= end; ) {
                int id = cd.getShort(e) & 0xffff, len = cd.getShort(e + 2) & 0xffff;
                if (e + 4 + len > end) throw new Failed("bad extra field length", false);
                if (id == 1) {
                    int need = (m.size == 0xffffffffL ? 8 : 0) + (m.compressedSize == 0xffffffffL ? 8 : 0)
                            + (m.header == 0xffffffffL ? 8 : 0);
                    if (len < need) throw new Failed("short ZIP64 extra field", false);
                    int f = e + 4;
                    if (m.size == 0xffffffffL) { m.size = cd.getLong(f); f += 8; }
                    if (m.compressedSize == 0xffffffffL) { m.compressedSize = cd.getLong(f); f += 8; }
                    if (m.header == 0xffffffffL) m.header = cd.getLong(f);
                }
                e += 4 + len;
            }
            for (int i = 0; i < device.members.length; i++)
                if (device.members[i].equals(m.name)) {
                    if (!found.add(m.name)) throw new Failed("duplicate " + m.name, false);
                    if (m.compressedSize != device.sizes[i] || m.size != device.fileSizes[i]
                            || (m.method == 0 ? m.size != m.compressedSize : m.method != 8))
                        throw new Failed(m.name + " is not as expected", false);
                    plan.add(m);
                }
            p = end + commentLen;
        }
        if (plan.size() != device.members.length) throw new Failed("the archive lacks expected members", false);
        return plan;
    }

    private void fetch(Member m) throws IOException {
        File part = part(context, m.name), whole = file(context, m.name), list = chunks(context, m.name);
        long size = m.compressedSize;
        long[] got = chunksGot(context, m.name, size);
        long have = bytes(got);
        if (have == 0) {
            part.delete();
            list.delete();
        }
        long free = Setup.freeStorageFirmware(context);
        if (!new File(Kernel.home(context), "setup-ignore-space").exists() && free < size - have + (256L << 20))
            throw new Failed("not enough free storage", true);
        if (have < size) {
            List<Integer> todo = new ArrayList<>();
            for (int i = 0; i < got.length; i++) if (got[i] < chunkSize(size, i)) todo.add(i);
            status.phase = Phase.DOWNLOADING;
            try (RandomAccessFile file = new RandomAccessFile(part, "rw");
                 FileOutputStream log = FirmwareChunkLog.append(list)) {
                if (!list.exists() || list.length() == 0 || part.length() < size) {
                    StringBuilder b = new StringBuilder();
                    for (int i = 0; i < got.length; i++)
                        if (got[i] == chunkSize(size, i)) b.append(i).append('\n');
                        else if (got[i] > 0) b.append(i).append('+').append(got[i]).append('\n');
                    log.write(b.toString().getBytes(StandardCharsets.US_ASCII));
                    log.getFD().sync();
                }
                if (file.length() != size) file.setLength(size);
                download(m, file.getChannel(), log, todo, got);
            }
        }
        status.phase = Phase.VERIFYING;
        if (m.method == 8) {
            byte[] data;
            try {
                data = inflate(readAll(part), m.size);
                if (crc(data) != m.crc) {
                    throw new Failed(m.name + ": wrong checksum", false);
                }
            } catch (Failed corrupt) {
                part.delete();
                list.delete();
                status.done = have(context);
                throw corrupt;
            }
            try (OutputStream out = new FileOutputStream(part)) { out.write(data); }
        } else if (crc(part) != m.crc) {
            addDone(-part.length());
            part.delete();
            list.delete();
            throw new IOException(m.name + ": wrong checksum, retrying");
        }
        if (!part.renameTo(whole)) throw new Failed("cannot rename " + part, false);
        list.delete();
        Log.i(TAG, "firmware: " + m.name + " downloaded");
    }

    private void download(Member m, FileChannel out, FileOutputStream log, List<Integer> todo, long[] got)
            throws IOException {
        AtomicInteger next = new AtomicInteger();
        AtomicReference<IOException> failure = new AtomicReference<>();
        int n = Math.min(ContainerSettings.getDownloadConnections(context), todo.size());
        Thread[] workers = new Thread[n];
        for (int w = 0; w < n; w++) {
            workers[w] = new Thread(() -> {
                // One heap buffer per worker, shared by its HTTP reads and positional writes.
                ByteBuffer buf = ByteBuffer.allocate(128 << 10);
                try {
                    for (int k; (k = next.getAndIncrement()) < todo.size(); ) {
                        if (stopped) throw new Stopped();
                        if (failure.get() != null) return;
                        int i = todo.get(k);
                        for (int attempt = 1; ; attempt++) {
                            try {
                                fetchChunk(m, i, got, out, log, buf, failure);
                                break;
                            } catch (Stopped | Failed e) {
                                throw e;
                            } catch (IOException e) {
                                if (attempt == 3 || failure.get() != null) throw e;
                                Log.w(TAG, "firmware chunk " + i + " of " + m.name + ": " + e + "; again");
                                try {
                                    Thread.sleep(1000L * attempt);
                                } catch (InterruptedException x) {
                                    throw new Stopped();
                                }
                            }
                        }
                    }
                } catch (IOException e) {
                    if (failure.compareAndSet(null, e)) disconnectAll();
                } catch (RuntimeException e) {
                    if (failure.compareAndSet(null, new IOException(e))) disconnectAll();
                }
            }, "IpaBox-firmware-" + w);
            workers[w].start();
        }
        long sampleAt = System.nanoTime(), sampleDone = status.done;
        for (Thread t : workers) {
            while (t.isAlive()) {
                try {
                    t.join(1000);
                } catch (InterruptedException e) {
                    stop();
                }
                long now = System.nanoTime();
                if (now - sampleAt >= 1_000_000_000L) {
                    double rate = (status.done - sampleDone) * 1e9 / (now - sampleAt);
                    status.speed = status.speed == 0 ? rate : 0.8 * status.speed + 0.2 * rate;
                    sampleAt = now;
                    sampleDone = status.done;
                }
            }
        }
        if (stopped) throw new Stopped();
        IOException e = failure.get();
        if (e != null) throw e;
    }

    private void fetchChunk(Member m, int i, long[] got, FileChannel out, FileOutputStream log, ByteBuffer buf,
                            AtomicReference<IOException> failure) throws IOException {
        long start = got[i];
        long from = i * CHUNK, to = Math.min(m.compressedSize, from + CHUNK), at = from + start;
        try {
            HttpURLConnection c = open(m.data + at, m.data + to - 1);
            try (InputStream in = c.getInputStream()) {
                byte[] bytes = buf.array();
                for (int n; at < to && (n = in.read(bytes, 0, (int) Math.min(bytes.length, to - at))) > 0; ) {
                    if (stopped) throw new Stopped();
                    if (failure.get() != null) return;
                    buf.clear();
                    buf.limit(n);
                    while (buf.hasRemaining()) at += out.write(buf, at);
                    addDone(n);
                }
            } finally {
                connections.remove(c);
                c.disconnect();
            }
            if (stopped) throw new Stopped();
            if (failure.get() == null && at < to) throw new IOException("the connection ended early");
        } finally {
            got[i] = at - from;
            if (at > from + start) {
                out.force(false);
                String line = at == to ? i + "\n" : i + "+" + (at - from) + "\n";
                synchronized (log) {
                    log.write(line.getBytes(StandardCharsets.US_ASCII));
                    log.getFD().sync();
                }
            }
        }
    }

    private long crc(File f) throws IOException {
        CRC32 crc = new CRC32();
        byte[] buf = new byte[4 << 20];
        try (InputStream in = new FileInputStream(f)) {
            for (int n; (n = in.read(buf)) > 0; ) {
                if (stopped) throw new Stopped();
                crc.update(buf, 0, n);
            }
        }
        return crc.getValue();
    }

    private static long crc(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data);
        return crc.getValue();
    }

    private static byte[] inflate(byte[] raw, long size) throws IOException {
        if (size > (64 << 20)) throw new Failed("deflated member of " + size + " bytes", false);
        Inflater inf = new Inflater(true);
        try {
            inf.setInput(raw);
            byte[] out = new byte[(int) size];
            int n = 0;
            while (n < out.length && !inf.finished()) {
                int k = inf.inflate(out, n, out.length - n);
                if (k == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                n += k;
            }
            if (n != out.length) throw new Failed("short deflated member", false);
            return out;
        } catch (DataFormatException e) {
            throw new Failed("bad deflated member", false);
        } finally {
            inf.end();
        }
    }

    private static byte[] readAll(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) { return readAll(in); }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        for (int n; (n = in.read(buf)) > 0; ) all.write(buf, 0, n);
        return all.toByteArray();
    }

    private byte[] get(long from, int count) throws IOException {
        if (from < 0 || count <= 0 || from > device.ipswSize - count)
            throw new Failed("bad archive range", false);
        HttpURLConnection c = open(from, from + count - 1);
        try (InputStream in = c.getInputStream()) { return FirmwareRange.metadata(in, count); }
        finally {
            connections.remove(c);
            c.disconnect();
        }
    }

    private HttpURLConnection open(long from, long to) throws IOException {
        if (stopped) throw new Stopped();
        if (from < 0 || to < from || to >= device.ipswSize)
            throw new Failed("bad archive range", false);
        String rangeHeader = FirmwareRange.requestHeader(from, to);
        HttpURLConnection c = (HttpURLConnection) new URL(device.ipswUrl).openConnection();
        connections.add(c);
        if (stopped) {
            connections.remove(c);
            c.disconnect();
            throw new Stopped();
        }
        c.setConnectTimeout(20000);
        c.setReadTimeout(30000);
        c.setRequestProperty("Accept-Encoding", "identity");
        c.setRequestProperty("Range", rangeHeader);
        if (etag != null) c.setRequestProperty("If-Range", etag);
        try {
            int code = c.getResponseCode();
            if (code == 200) throw new Failed("firmware changed on server", false);
            if (code == 404 || code == 410) throw new Failed("firmware unavailable (" + code + ")", false);
            if (code == 416 && !FirmwareRange.unsatisfiedSameArchive(
                    FirmwareRange.singleContentRange(c.getHeaderFields()), device.ipswSize))
                throw new Failed("unexpected firmware size", false);
            if (code == 501)
                throw new Failed("HTTP 501: server does not support this request", false);
            if (code != 206) throw new IOException("HTTP " + code);
            Map<String, List<String>> headers = c.getHeaderFields();
            if (!FirmwareRange.sameArchive(FirmwareRange.singleContentRange(headers),
                    device.ipswSize, from, to))
                throw new Failed("unexpected firmware size", false);
            if (etag == null) etag = FirmwareRange.strongETag(headers);
            return c;
        } catch (IOException e) {
            connections.remove(c);
            c.disconnect();
            throw e;
        }
    }
}
