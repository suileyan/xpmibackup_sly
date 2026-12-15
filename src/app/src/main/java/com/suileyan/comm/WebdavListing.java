package com.suileyan.comm;

import com.suileyan.cloud.RemoteEntry;

import java.io.IOException;
import java.io.Reader;
import java.net.URLDecoder;
import java.util.function.Consumer;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/** 按 response 解析，不在内存中保留整份 PROPFIND 或 XML 树。 */
final class WebdavListing extends DefaultHandler {
    private final Consumer<RemoteEntry> sink;
    private boolean first = true;
    private boolean inResponse, directory;
    private String href, length, field;
    private final StringBuilder text = new StringBuilder();

    private WebdavListing(Consumer<RemoteEntry> sink) {
        this.sink = sink;
    }

    static void parse(Reader body, Consumer<RemoteEntry> sink) throws Exception {
        var factory = SAXParserFactory.newInstance();
        factory.setNamespaceAware(true);
        var xml = factory.newSAXParser().getXMLReader();
        var handler = new WebdavListing(sink);
        xml.setContentHandler(handler);
        xml.setErrorHandler(handler);
        xml.setEntityResolver(handler);
        xml.parse(new InputSource(new NoDtdReader(body)));
    }

    // Android 和桌面 SAX 提供的 feature 不同，统一在已解码的字符流上拒绝 DTD。
    private static final class NoDtdReader extends Reader {
        private static final String DTD = "<!DOCTYPE";
        private final Reader input;
        private int matched;

        NoDtdReader(Reader input) { this.input = input; }

        @Override public int read(char[] buf, int offset, int count) throws IOException {
            int n = input.read(buf, offset, count);
            for (int i = offset; i < offset + n; i++) {
                char c = buf[i];
                matched = c == DTD.charAt(matched) ? matched + 1 : (c == '<' ? 1 : 0);
                if (matched == DTD.length()) throw new IOException("WebDAV 不接受 DTD");
            }
            return n;
        }

        @Override public void close() throws IOException { input.close(); }
    }

    @Override public InputSource resolveEntity(String publicId, String systemId) throws SAXException {
        throw new SAXException("WebDAV 不接受外部实体");
    }

    @Override public void startElement(String uri, String local, String qName, Attributes attrs) throws SAXException {
        if ("response".equalsIgnoreCase(local)) {
            if (inResponse) throw new SAXException("嵌套的 WebDAV response");
            inResponse = true;
            href = length = null;
            directory = false;
        } else if (inResponse) {
            if ("collection".equalsIgnoreCase(local)) directory = true;
            if (field == null && ((href == null && "href".equalsIgnoreCase(local))
                    || (length == null && "getcontentlength".equalsIgnoreCase(local)))) {
                field = local;
                text.setLength(0);
            }
        }
    }

    @Override public void characters(char[] data, int start, int count) throws SAXException {
        if (field == null) return;
        if (text.length() + count > 65536) throw new SAXException("WebDAV 字段过长");
        text.append(data, start, count);
    }

    @Override public void endElement(String uri, String local, String qName) throws SAXException {
        if (local.equals(field)) {
            if ("href".equalsIgnoreCase(field)) href = text.toString().trim();
            else length = text.toString().trim();
            field = null;
        }
        if (!"response".equalsIgnoreCase(local)) return;
        inResponse = false;
        if (href == null) return;
        if (first) {
            first = false; // 首项为目录自身，即使名称为空也跳过。
            return;
        }
        int end = href.endsWith("/") ? href.length() - 1 : href.length();
        var name = href.substring(href.lastIndexOf('/', end - 1) + 1, end);
        try {
            name = URLDecoder.decode(name, "UTF-8");
        } catch (IllegalArgumentException | java.io.UnsupportedEncodingException ignored) {
            // 保持兼容：部分 NAS 返回含裸 % 的文件名。
        }
        if (name.indexOf(0) >= 0 || name.indexOf(47) >= 0 || name.indexOf(92) >= 0) return;
        name = name.trim();
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)) return;
        long size = 0;
        if (!directory && length != null && !length.isEmpty()) {
            try {
                size = Long.parseLong(length);
            } catch (NumberFormatException ex) {
                throw new SAXException("WebDAV 文件长度异常", ex);
            }
            if (size < 0) throw new SAXException("WebDAV 文件长度异常");
        }
        sink.accept(new RemoteEntry(name, size, directory, System.currentTimeMillis()));
    }
}
