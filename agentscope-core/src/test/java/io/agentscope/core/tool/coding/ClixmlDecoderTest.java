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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ClixmlDecoderTest {

    private static final String HEADER = "#< CLIXML\n";
    private static final String NAMESPACE =
            "xmlns=\"http://schemas.microsoft.com/powershell/2004/04\"";

    private static String decode(String text) {
        return ClixmlDecoder.decode(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String objs(String body) {
        return HEADER + "<Objs Version=\"1.1.0.1\" " + NAMESPACE + ">" + body + "</Objs>";
    }

    @Test
    void decodesErrorRecordsAndEscapes() {
        String text = objs("<S S=\"Error\">boom_x000D__x000A_</S><S S=\"Error\">line2</S>");

        assertEquals("boom\r\nline2", decode(text));
    }

    @Test
    void decodesEveryStreamAndSkipsProgress() {
        String text =
                objs(
                        "<S S=\"Warning\">warn</S><S S=\"Verbose\">verb</S><S"
                                + " S=\"Debug\">dbg</S><Obj S=\"information\""
                                + " RefId=\"0\"><ToString>info</ToString></Obj><Obj S=\"progress\""
                                + " RefId=\"1\"><ToString>ignored</ToString></Obj><S"
                                + " S=\"Error\">err</S>");

        assertEquals("warn\nverb\ndbg\ninfo\nerr", decode(text));
    }

    @Test
    void decodesEscapedAnsiSequencesAndStripsThem() {
        String text = objs("<S S=\"Error\">_x001B_[31mred_x001B_[0m</S>");

        assertEquals("red", decode(text));
    }

    @Test
    void keepsRawAnsiWhenXmlIsInvalid() {
        String text = objs("<S S=\"Error\">\u001b[31mred\u001b[0m</S>");

        assertEquals(text, decode(text));
    }

    @Test
    void decodesEscapedSurrogatePair() {
        String text = objs("<S S=\"Error\">_xD83D__xDE00_</S>");

        assertEquals("\uD83D\uDE00", decode(text));
    }

    @Test
    void replacesLoneSurrogateWithReplacementCharacter() {
        String text = objs("<S S=\"Error\">a_xD83D_b</S>");

        assertEquals("a\uFFFDb", decode(text));
    }

    @Test
    void returnsPlainStderrUnchanged() {
        String text = "native command stderr\nsecond line\n";

        assertEquals(text, decode(text));
    }

    @Test
    void returnsMalformedXmlUnchanged() {
        String text = HEADER + "<Objs Version=\"1.1.0.1\"><S S=\"Error\">unclosed</Objs>";

        assertEquals(text, decode(text));
    }

    @Test
    void preservesTextBeforeHeader() {
        String text = "native line\n" + objs("<S S=\"Error\">decoded</S>");

        assertEquals("native line\ndecoded", decode(text));
    }

    @Test
    void returnsUnchangedForUnexpectedStreamOrRecord() {
        String unknownStream = objs("<S S=\"bogus\">x</S>");
        String objError = objs("<Obj S=\"error\"><ToString>x</ToString></Obj>");
        String missingToString = objs("<Obj S=\"information\"></Obj>");

        assertEquals(unknownStream, decode(unknownStream));
        assertEquals(objError, decode(objError));
        assertEquals(missingToString, decode(missingToString));
    }

    @Test
    void returnsUnchangedForEmptyObjsOrNonBlankText() {
        String empty = objs("");
        String rootText = objs("junk<S S=\"Error\">x</S>");
        String tailText = objs("<S S=\"Error\">x</S>tail");

        assertEquals(empty, decode(empty));
        assertEquals(rootText, decode(rootText));
        assertEquals(tailText, decode(tailText));
    }

    @Test
    void dropsStreamWhenOnlyProgressRecordsExist() {
        String text = objs("<Obj S=\"progress\"><ToString>p</ToString></Obj>");

        assertEquals("", decode(text));
    }

    @Test
    void acceptsTrailingWhitespaceButNotTrailingJunk() {
        String trailingWhitespace = objs("<S S=\"Error\">ok</S>") + "\n  ";
        String trailingJunk = objs("<S S=\"Error\">ok</S>") + "junk";

        assertEquals("ok", decode(trailingWhitespace));
        assertEquals(trailingJunk, decode(trailingJunk));
    }

    @Test
    void returnsUnchangedWhenObjsElementIsMissing() {
        String headerOnly = HEADER + "not xml at all";
        String otherRoot = HEADER + "<Other><S S=\"Error\">x</S></Other>";

        assertEquals(headerOnly, decode(headerOnly));
        assertEquals(otherRoot, decode(otherRoot));
    }

    @Test
    void decodesRecordsWithoutNamespace() {
        String text = HEADER + "<Objs><S S=\"Error\">plain</S></Objs>";

        assertEquals("plain", decode(text));
    }

    @Test
    void appendsNewlineToNonErrorRecordsMissingOne() {
        String warning = objs("<S S=\"Warning\">w_x000A_</S>");
        String info = objs("<Obj S=\"information\"><ToString>info</ToString></Obj>");

        assertEquals("w\n", decode(warning));
        assertEquals("info\n", decode(info));
    }

    @Test
    void checksTrailingNewlineBeforeStrippingAnsi() {
        String warning = objs("<S S=\"Warning\">msg_x000A__x001B_[0m</S>");
        String error = objs("<S S=\"Error\">err_x000A__x001B_[0m</S>");

        assertEquals("msg\n\n", decode(warning));
        assertEquals("err\n", decode(error));
    }

    @Test
    void acceptsCrlfHeader() {
        String text =
                "#< CLIXML\r\n"
                        + "<Objs Version=\"1.1.0.1\" "
                        + NAMESPACE
                        + "><S S=\"Error\">crlf</S></Objs>";

        assertEquals("crlf", decode(text));
    }
}
