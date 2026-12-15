package com.suileyan.comm;

import com.suileyan.cloud.RemoteEntry;
import java.io.Reader;
import java.io.StringReader;
import java.util.ArrayList;

/** 用 -Xmx12m 覆盖 700 GiB / 16 MiB 所需的 44800 个分片条目。 */
public final class WebdavListingT {
    private static final int COUNT = 44800;
    private static final String HEADER = "<D:multistatus xmlns:D='DAV:'><D:response><D:href>/dav/</D:href></D:response>";
    private static final String FOOTER = "</D:multistatus>";

    static String entry(String name) {
        return "<D:response><D:href>/dav/MIUI/backup/20261215_170000/" + name
                + "</D:href><D:propstat><D:prop><D:resourcetype/><D:getcontentlength>16777216</D:getcontentlength>"
                + "</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>";
    }

    static class Listing extends Reader {
        int next, offset, chars;
        String chunk = HEADER;
        @Override public int read(char[] b, int off, int len) {
            if (offset == chunk.length()) {
                if (next < COUNT) chunk = entry("scale.bak.part" + ("00000" + next).substring(Integer.toString(next).length()));
                else if (next == COUNT) chunk = entry("descript.xml") + FOOTER;
                else return -1;
                offset = 0;
                next++;
            }
            int n = Math.min(len, chunk.length() - offset);
            chunk.getChars(offset, offset + n, b, off);
            offset += n;
            chars += n;
            return n;
        }
        @Override public void close() {}
    }

    public static void main(String[] args) throws Exception {
        if (!WebdavListingT.class.desiredAssertionStatus()) throw new IllegalStateException("use -ea");
        var reader = new Listing();
        var entries = new ArrayList<RemoteEntry>();
        WebdavListing.parse(reader, entries::add);
        assert entries.size() == COUNT + 1 && entries.get(0).size == 16777216;
        assert entries.get(COUNT - 1).name.equals("scale.bak.part44799");
        assert BackupRetention.hasDescriptor(entries);
        entries.clear();
        WebdavListing.parse(new Listing(), e -> { if (BackupRetention.relevant(e)) entries.add(e); });
        assert entries.size() == 1 && BackupRetention.hasDescriptor(entries);
        entries.clear();
        WebdavListing.parse(new StringReader(HEADER + entry("%E4%B8%AD%2B&amp;x") + entry("%2F")
                + entry("%5C") + entry("%2e%2e") + entry("%00x") + entry("a.mibackpart.123.1")
                + "<response><href>/dir/</href><collection/></response>" + FOOTER), entries::add);
        assert entries.size() == 3 && entries.get(0).name.equals("中+&x") && entries.get(2).directory;
        assert BackupRetention.relevant(entries.get(1));
        for (String xml : new String[]{"<!DOCTYPE root><root/>", HEADER + entry("x"), HEADER + entry("x".repeat(65537)) + FOOTER}) {
            try {
                WebdavListing.parse(new StringReader(xml) {
                    @Override public int read(char[] b, int off, int len) throws java.io.IOException {
                        return super.read(b, off, Math.min(len, 2));
                    }
                }, entries::add);
                throw new AssertionError("accepted invalid XML");
            } catch (java.io.IOException | org.xml.sax.SAXException expected) { }
        }
        System.out.println("WebdavListingT PASS parts=" + COUNT + " chars=" + reader.chars + " heap=" + Runtime.getRuntime().maxMemory());
    }
}
