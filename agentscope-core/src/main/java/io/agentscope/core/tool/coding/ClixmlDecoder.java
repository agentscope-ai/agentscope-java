/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.tool.coding;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

/**
 * Turns PowerShell's CLIXML error stream back into readable text.
 *
 * <p>{@code -EncodedCommand} makes Windows PowerShell 5.1 serialize its error, warning, and
 * progress records as {@code #< CLIXML} XML instead of plain lines. Passing that XML to the model
 * hides the actual message, so the stream records are extracted, their {@code _xHHHH_} escapes
 * decoded, and ANSI color codes removed. Anything that is not a CLIXML stream — a native command's
 * stderr, truncated output, or unexpected XML — is returned as decoded text unchanged.
 */
final class ClixmlDecoder {

    private static final Pattern CLIXML_HEADER =
            Pattern.compile("^#< CLIXML\\r?\\n", Pattern.MULTILINE);
    private static final Pattern CLIXML_ESCAPE = Pattern.compile("_x([0-9A-Fa-f]{4})_");
    private static final Pattern ANSI_ESCAPE = Pattern.compile("\u001b\\[[0-9;?]*[ -/]*[@-~]");
    private static final Set<String> CLIXML_STREAMS =
            Set.of("error", "warning", "verbose", "debug", "information");

    private static final ErrorHandler STRICT_ERROR_HANDLER =
            new ErrorHandler() {
                @Override
                public void warning(SAXParseException exception) {
                    // Parsing falls back to the original text on any error below.
                }

                @Override
                public void error(SAXParseException exception) throws SAXException {
                    throw exception;
                }

                @Override
                public void fatalError(SAXParseException exception) throws SAXException {
                    throw exception;
                }
            };

    private ClixmlDecoder() {}

    /**
     * Decodes captured stderr bytes, returning readable stderr text.
     *
     * @param data the captured stderr bytes
     * @return readable stderr text, or the decoded text unchanged when it is not a CLIXML stream
     */
    static String decode(byte[] data) {
        String text = new String(data, StandardCharsets.UTF_8);
        Matcher header = CLIXML_HEADER.matcher(text);
        if (!header.find()) {
            return text;
        }

        int start = text.indexOf("<Objs", header.end());
        if (start < 0) {
            return text;
        }
        Document document = parse(text.substring(start));
        Element root = document == null ? null : document.getDocumentElement();
        if (root == null || !"Objs".equals(localName(root))) {
            return text;
        }

        List<Element> records = new ArrayList<>();
        for (Node child = root.getFirstChild(); child != null; child = child.getNextSibling()) {
            short type = child.getNodeType();
            if (type == Node.ELEMENT_NODE) {
                records.add((Element) child);
            } else if (isText(type) && !isBlank(child.getNodeValue())) {
                // Raw stderr text between records may contain literal XML entity text.
                return text;
            }
        }
        if (records.isEmpty()) {
            return text;
        }

        StringBuilder parts = new StringBuilder();
        for (Element record : records) {
            String stream = record.getAttribute("S").toLowerCase(Locale.ROOT);
            if (stream.equals("progress")) {
                continue;
            }
            if (!CLIXML_STREAMS.contains(stream)) {
                return text;
            }
            String tag = localName(record);
            String value;
            if ("Obj".equals(tag) && stream.equals("information")) {
                Element toString = findChild(record, "ToString");
                if (toString == null) {
                    return text;
                }
                value = directText(toString);
            } else if ("S".equals(tag)) {
                value = directText(record);
            } else {
                return text;
            }
            value = decodeEscapes(value);
            parts.append(stripAnsi(value));
            if (!stream.equals("error") && !value.endsWith("\n") && !value.endsWith("\r")) {
                parts.append('\n');
            }
        }
        return text.substring(0, header.start()) + text.substring(header.end(), start) + parts;
    }

    private static Document parse(String xml) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            builder.setErrorHandler(STRICT_ERROR_HANDLER);
            return builder.parse(new InputSource(new StringReader(xml)));
        } catch (ParserConfigurationException | SAXException | IOException e) {
            return null;
        }
    }

    private static String decodeEscapes(String value) {
        Matcher matcher = CLIXML_ESCAPE.matcher(value);
        StringBuilder decoded = new StringBuilder(value.length());
        while (matcher.find()) {
            char codeUnit = (char) Integer.parseInt(matcher.group(1), 16);
            matcher.appendReplacement(decoded, Matcher.quoteReplacement(String.valueOf(codeUnit)));
        }
        matcher.appendTail(decoded);
        return normalizeSurrogates(decoded.toString());
    }

    /**
     * Replaces unpaired UTF-16 surrogates with the replacement character while keeping valid
     * pairs, mirroring a UTF-16 decode with replacement of lone surrogate code units.
     */
    private static String normalizeSurrogates(String value) {
        StringBuilder normalized = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < value.length() && Character.isLowSurrogate(value.charAt(i + 1))) {
                    normalized.append(c).append(value.charAt(++i));
                } else {
                    normalized.append('\uFFFD');
                }
            } else if (Character.isLowSurrogate(c)) {
                normalized.append('\uFFFD');
            } else {
                normalized.append(c);
            }
        }
        return normalized.toString();
    }

    private static String stripAnsi(String value) {
        return ANSI_ESCAPE.matcher(value).replaceAll("");
    }

    private static String localName(Element element) {
        String name = element.getLocalName();
        return name != null ? name : element.getNodeName();
    }

    private static Element findChild(Element parent, String wantedName) {
        for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child.getNodeType() == Node.ELEMENT_NODE
                    && wantedName.equals(localName((Element) child))) {
                return (Element) child;
            }
        }
        return null;
    }

    /** Returns the text before the first child element, like ElementTree's {@code .text}. */
    private static String directText(Element element) {
        StringBuilder text = new StringBuilder();
        for (Node child = element.getFirstChild(); child != null; child = child.getNextSibling()) {
            short type = child.getNodeType();
            if (type == Node.ELEMENT_NODE) {
                break;
            }
            if (isText(type)) {
                text.append(child.getNodeValue());
            }
        }
        return text.toString();
    }

    private static boolean isText(short nodeType) {
        return nodeType == Node.TEXT_NODE || nodeType == Node.CDATA_SECTION_NODE;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
