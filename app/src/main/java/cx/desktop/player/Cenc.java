package cx.desktop.player;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ClearKey decryption of fragmented MP4 (DASH CENC), in place and without changing any size, so
 * byte ranges and segment offsets stay valid: an init segment's encrypted sample entries get their
 * original format back ('sinf' and 'pssh' become 'free'), and the samples of media segments are
 * decrypted ('cenc' AES-CTR, 'cbcs' / 'cbc1' AES-CBC). VLC then plays the stream as clear DASH.
 */
public final class Cenc {
    /** Per track (from the init segment): scheme, IV size, constant IV, pattern, KID (hex). */
    static final class Track {
        String scheme = "cenc"; int ivSize = 8; byte[] constIv; int crypt; int skip; String kid = "";
    }

    /** One playback: the keys (KID hex -> key) and the tracks seen in its init segments. */
    public static final class Session {
        final Map<String, byte[]> keys;
        final Map<Integer, Track> tracks = new ConcurrentHashMap<>();
        public Session(Map<String, byte[]> keys) { this.keys = keys; }
        public boolean hasKeys() { return !keys.isEmpty(); }
        public void addKeys(Map<String, byte[]> more) { keys.putAll(more); }
    }

    private Cenc() {}

    private static int u32(byte[] b, int o) { return ((b[o] & 0xff) << 24) | ((b[o + 1] & 0xff) << 16) | ((b[o + 2] & 0xff) << 8) | (b[o + 3] & 0xff); }
    private static long u64(byte[] b, int o) { return ((long) u32(b, o) << 32) | (u32(b, o + 4) & 0xffffffffL); }
    private static int u16(byte[] b, int o) { return ((b[o] & 0xff) << 8) | (b[o + 1] & 0xff); }
    private static String type(byte[] b, int o) { return new String(b, o + 4, 4, StandardCharsets.ISO_8859_1); }
    private static void setType(byte[] b, int o, String t) { byte[] x = t.getBytes(StandardCharsets.ISO_8859_1); System.arraycopy(x, 0, b, o + 4, 4); }
    private static String hex(byte[] b, int o, int n) { StringBuilder s = new StringBuilder(); for (int i = 0; i < n; i++) s.append(String.format("%02x", b[o + i] & 0xff)); return s.toString(); }

    /** [start, end) of a box and where its payload starts. */
    private static final class Box { int start, end, payload; String type; }

    private static List<Box> boxes(byte[] b, int from, int to) {
        List<Box> out = new ArrayList<>();
        int p = from;
        while (p + 8 <= to) {
            long size = u32(b, p) & 0xffffffffL; int header = 8;
            if (size == 1) { if (p + 16 > to) break; size = u64(b, p + 8); header = 16; }
            else if (size == 0) size = to - p;
            if (size < header || p + size > to) break;
            Box x = new Box(); x.start = p; x.end = (int) (p + size); x.payload = p + header; x.type = type(b, p);
            out.add(x);
            p = x.end;
        }
        return out;
    }

    private static Box child(byte[] b, Box parent, String t, int skip) {
        for (Box x : boxes(b, parent.payload + skip, parent.end)) if (x.type.equals(t)) return x;
        return null;
    }

    /** True for a buffer that starts with an MP4 box (init or media segment). */
    public static boolean looksLikeMp4(byte[] b, int n) {
        if (n < 8) return false;
        String t = type(b, 0);
        return t.equals("ftyp") || t.equals("styp") || t.equals("moof") || t.equals("moov") || t.equals("sidx") || t.equals("emsg") || t.equals("free") || t.equals("prft");
    }

    /** Decrypts / rewrites [b] in place; [rangeStart] is the file offset of b[0] (byte ranges). */
    public static void process(byte[] b, int n, long rangeStart, Session s) throws Exception {
        for (Box top : boxes(b, 0, n)) {
            if (top.type.equals("moov")) init(b, top, s);
            else if (top.type.equals("moof")) media(b, n, top, rangeStart, s);
        }
    }

    // ---------------- init segment ----------------
    private static void init(byte[] b, Box moov, Session s) {
        for (Box x : boxes(b, moov.payload, moov.end)) {
            if (x.type.equals("pssh")) setType(b, x.start, "free");
            if (!x.type.equals("trak")) continue;
            Box tkhd = child(b, x, "tkhd", 0);
            if (tkhd == null) continue;
            int version = b[tkhd.payload] & 0xff;
            int trackId = u32(b, tkhd.payload + (version == 1 ? 20 : 12));
            Box mdia = child(b, x, "mdia", 0); if (mdia == null) continue;
            Box minf = child(b, mdia, "minf", 0); if (minf == null) continue;
            Box stbl = child(b, minf, "stbl", 0); if (stbl == null) continue;
            Box stsd = child(b, stbl, "stsd", 0); if (stsd == null) continue;
            for (Box entry : boxes(b, stsd.payload + 8, stsd.end)) {
                int fixed;
                if (entry.type.equals("encv")) fixed = 78;
                else if (entry.type.equals("enca")) fixed = 28;
                else continue;
                Box sinf = null;
                for (Box c : boxes(b, entry.payload + fixed, entry.end)) if (c.type.equals("sinf")) sinf = c;
                if (sinf == null) continue;
                Track t = new Track();
                String original = null;
                for (Box c : boxes(b, sinf.payload, sinf.end)) {
                    if (c.type.equals("frma")) original = new String(b, c.payload, 4, StandardCharsets.ISO_8859_1);
                    if (c.type.equals("schm")) t.scheme = new String(b, c.payload + 4, 4, StandardCharsets.ISO_8859_1);
                    if (c.type.equals("schi")) {
                        Box tenc = child(b, c, "tenc", 0);
                        if (tenc != null) {
                            int p = tenc.payload, v = b[p] & 0xff;
                            if (v >= 1) { t.crypt = (b[p + 5] >> 4) & 0x0f; t.skip = b[p + 5] & 0x0f; }
                            t.ivSize = b[p + 7] & 0xff;
                            t.kid = hex(b, p + 8, 16);
                            if ((b[p + 6] & 0xff) == 1 && t.ivSize == 0) {
                                int cl = b[p + 24] & 0xff; t.constIv = new byte[cl]; System.arraycopy(b, p + 25, t.constIv, 0, cl);
                            }
                        }
                    }
                }
                if (original == null) continue;
                s.tracks.put(trackId, t);
                setType(b, entry.start, original);
                setType(b, sinf.start, "free");
            }
        }
    }

    // ---------------- media segment ----------------
    private static final byte[] PIFF = {(byte) 0xa2, 0x39, 0x4f, 0x52, 0x5a, (byte) 0x9b, 0x4f, 0x14, (byte) 0xa2, 0x44, 0x6c, 0x42, 0x7c, 0x64, (byte) 0x8d, (byte) 0xf4};

    private static void media(byte[] b, int n, Box moof, long rangeStart, Session s) throws Exception {
        for (Box traf : boxes(b, moof.payload, moof.end)) {
            if (!traf.type.equals("traf")) continue;
            Box tfhd = child(b, traf, "tfhd", 0);
            if (tfhd == null) continue;
            int flags = u32(b, tfhd.payload) & 0xffffff, p = tfhd.payload + 4;
            int trackId = u32(b, p); p += 4;
            long baseOffset = -1;
            if ((flags & 0x1) != 0) { baseOffset = u64(b, p); p += 8; }
            if ((flags & 0x2) != 0) p += 4;
            if ((flags & 0x8) != 0) p += 4;
            int defaultSize = 0;
            if ((flags & 0x10) != 0) defaultSize = u32(b, p);
            Track t = s.tracks.get(trackId);
            if (t == null) {
                // Init not seen in this session (e.g. one track): the only track known, if any.
                if (s.tracks.size() == 1) t = s.tracks.values().iterator().next(); else continue;
            }
            byte[] key = s.keys.get(t.kid);
            if (key == null && s.keys.size() == 1) key = s.keys.values().iterator().next();
            if (key == null) continue;
            int base = baseOffset >= 0 ? (int) (baseOffset - rangeStart) : moof.start;

            // Sample positions and sizes from the trun boxes.
            List<int[]> samples = new ArrayList<>();
            int next = base;
            for (Box trun : boxes(b, traf.payload, traf.end)) {
                if (!trun.type.equals("trun")) continue;
                int tf = u32(b, trun.payload) & 0xffffff, q = trun.payload + 4;
                int count = u32(b, q); q += 4;
                int pos = next;
                if ((tf & 0x1) != 0) { pos = base + u32(b, q); q += 4; }
                if ((tf & 0x4) != 0) q += 4;
                for (int i = 0; i < count; i++) {
                    if ((tf & 0x100) != 0) q += 4;
                    int size = defaultSize;
                    if ((tf & 0x200) != 0) { size = u32(b, q); q += 4; }
                    if ((tf & 0x400) != 0) q += 4;
                    if ((tf & 0x800) != 0) q += 4;
                    samples.add(new int[]{pos, size});
                    pos += size;
                }
                next = pos;
            }

            // IVs and subsamples: 'senc' (or the PIFF uuid box with the same layout).
            Box senc = null; int sencSkip = 0;
            for (Box c : boxes(b, traf.payload, traf.end)) {
                if (c.type.equals("senc")) { senc = c; sencSkip = 0; }
                else if (c.type.equals("uuid") && java.util.Arrays.equals(java.util.Arrays.copyOfRange(b, c.payload, c.payload + 16), PIFF)) { senc = c; sencSkip = 16; }
            }
            if (senc == null) continue;
            int q = senc.payload + sencSkip;
            int sflags = u32(b, q) & 0xffffff; q += 4;
            int count = u32(b, q); q += 4;
            for (int i = 0; i < count && i < samples.size(); i++) {
                byte[] iv = new byte[16];
                if (t.ivSize > 0) { System.arraycopy(b, q, iv, 0, t.ivSize); q += t.ivSize; }
                else if (t.constIv != null) System.arraycopy(t.constIv, 0, iv, 0, Math.min(16, t.constIv.length));
                int[] sample = samples.get(i);
                int[][] subs;
                if ((sflags & 0x2) != 0) {
                    int sc = u16(b, q); q += 2;
                    subs = new int[sc][];
                    for (int k = 0; k < sc; k++) { subs[k] = new int[]{u16(b, q), u32(b, q + 2)}; q += 6; }
                } else subs = new int[][]{{0, sample[1]}};
                if (sample[0] < 0 || sample[0] + sample[1] > n) continue; // outside this buffer (partial range)
                decryptSample(b, sample[0], subs, iv, key, t);
            }
            setType(b, senc.start, "free");
            for (Box c : boxes(b, traf.payload, traf.end)) if (c.type.equals("saiz") || c.type.equals("saio")) setType(b, c.start, "free");
        }
    }

    private static void decryptSample(byte[] b, int pos, int[][] subs, byte[] iv, byte[] key, Track t) throws Exception {
        SecretKeySpec k = new SecretKeySpec(key, "AES");
        boolean cbc = t.scheme.equals("cbcs") || t.scheme.equals("cbc1");
        if (!cbc) {
            // 'cenc': AES-CTR, one key stream across the encrypted parts of the sample.
            Cipher c = Cipher.getInstance("AES/CTR/NoPadding");
            c.init(Cipher.DECRYPT_MODE, k, new IvParameterSpec(iv));
            int p = pos;
            for (int[] sub : subs) {
                p += sub[0];
                if (sub[1] > 0) { c.update(b, p, sub[1], b, p); p += sub[1]; }
            }
            return;
        }
        // 'cbcs' (pattern, IV again at each subsample) or 'cbc1' (whole blocks, one chain).
        Cipher c = Cipher.getInstance("AES/CBC/NoPadding");
        int p = pos;
        boolean pattern = t.scheme.equals("cbcs") && (t.crypt > 0 || t.skip > 0);
        if (!t.scheme.equals("cbcs")) c.init(Cipher.DECRYPT_MODE, k, new IvParameterSpec(iv));
        for (int[] sub : subs) {
            p += sub[0];
            int len = sub[1];
            if (t.scheme.equals("cbcs")) c.init(Cipher.DECRYPT_MODE, k, new IvParameterSpec(iv));
            int blocks = len / 16, q = p;
            if (!pattern) {
                if (blocks > 0) c.update(b, q, blocks * 16, b, q);
            } else {
                int done = 0;
                while (done < blocks) {
                    int cr = Math.min(t.crypt, blocks - done);
                    if (cr > 0) c.update(b, q, cr * 16, b, q);
                    q += (cr + t.skip) * 16; done += cr + t.skip;
                }
            }
            p += len;
        }
    }

    /** Keys from a playlist: "kid:key" hex pairs (comma separated) or ClearKey JSON {"keys":[...]}. */
    public static Map<String, byte[]> parseKeys(String spec) {
        Map<String, byte[]> out = new java.util.HashMap<>();
        if (spec == null) return out;
        String v = spec.trim();
        if (v.startsWith("{")) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"k\"\\s*:\\s*\"([^\"]+)\"[^}]*?\"kid\"\\s*:\\s*\"([^\"]+)\"|\"kid\"\\s*:\\s*\"([^\"]+)\"[^}]*?\"k\"\\s*:\\s*\"([^\"]+)\"").matcher(v);
            while (m.find()) {
                String k = m.group(1) != null ? m.group(1) : m.group(4), kid = m.group(2) != null ? m.group(2) : m.group(3);
                try { out.put(hex(b64(kid), 0, 16), b64(k)); } catch (Exception ignored) {}
            }
            return out;
        }
        for (String pair : v.split(",")) {
            String[] kv = pair.trim().split(":");
            if (kv.length != 2) continue;
            String kid = kv[0].trim().replace("-", "").toLowerCase(), key = kv[1].trim().toLowerCase();
            if (kid.matches("[0-9a-f]{32}") && key.matches("[0-9a-f]{32}")) out.put(kid, unhex(key));
        }
        return out;
    }
    static byte[] b64(String s) { return java.util.Base64.getUrlDecoder().decode(s.replace('+', '-').replace('/', '_').replace("=", "")); }
    public static byte[] unhex(String h) { byte[] o = new byte[h.length() / 2]; for (int i = 0; i < o.length; i++) o[i] = (byte) Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16); return o; }
}
