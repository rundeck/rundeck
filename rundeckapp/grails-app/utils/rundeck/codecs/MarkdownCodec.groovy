/*
 * Copyright 2016 SimplifyOps, Inc. (http://simplifyops.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package rundeck.codecs

import org.commonmark.node.*;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.NodeRenderer;
import org.commonmark.renderer.html.CoreHtmlNodeRenderer;
import org.commonmark.renderer.html.HtmlNodeRendererContext;
import org.commonmark.renderer.html.HtmlNodeRendererFactory;
import org.commonmark.renderer.html.HtmlRenderer;
import org.commonmark.Extension;
import org.commonmark.ext.gfm.tables.TablesExtension;

/*
 * MarkdownCodec.java
 * 
 * User: greg
 * Created: Nov 29, 2007 12:33:11 PM
 * $Id: MarkdownCodec.groovy 357 2007-11-29 21:10:38Z gschueler $
 */

 /**
  * MarkdownCodec converts markdown text to html, using {@link HtmlRenderer}
  */
class MarkdownCodec {
    static List<Extension> extensions = Arrays.asList(TablesExtension.create());
    static Parser parser = Parser.builder()
            .extensions(Arrays.asList(TablesExtension.create())).build();
    static HtmlRenderer renderer = HtmlRenderer.builder()
            .extensions(extensions)
            .escapeHtml(true)
            .nodeRendererFactory({ HtmlNodeRendererContext context -> new HtmlCommentStrippingRenderer(context) } as HtmlNodeRendererFactory)
            .build();

    static String decodeStr (String str){
        Node doc = parser.parse(str);
        return SanitizedHTMLCodec.encode("<article class=\"markdown-body\">" + renderer.render(doc) + "</article>");
    }
    static decode = { str ->
        return decodeStr(str)
    }

    /**
     * Renders {@link HtmlBlock} and {@link HtmlInline} nodes so that raw HTML comments
     * (e.g. directive comments such as {@code <!-- fgcolor: #ffffff -->}) never leak into
     * the output as visible escaped text (see RUN-4945).
     * <p>
     * Security invariant: for any {@link HtmlBlock} or {@link HtmlInline} node, this renderer
     * either (a) emits nothing at all, when the node's literal consists solely of one or more
     * complete HTML comments plus whitespace, or (b) emits a fixed,
     * attribute-free {@code <br />} when the literal is exactly a bare line break tag, or (c) delegates entirely to
     * {@link CoreHtmlNodeRenderer}, which escapes the literal because
     * {@link HtmlNodeRendererContext#shouldEscapeHtml()} is {@code true} (RUN-4543). There is no
     * other branch that could emit raw, unescaped HTML.
     */
    @groovy.transform.CompileStatic
    static class HtmlCommentStrippingRenderer implements NodeRenderer {
        private static final java.util.regex.Pattern BARE_BR = ~/(?i)<br\s*\/?>/
        private final CoreHtmlNodeRenderer coreRenderer
        private final HtmlNodeRendererContext context

        HtmlCommentStrippingRenderer(HtmlNodeRendererContext context) {
            this.context = context
            this.coreRenderer = new CoreHtmlNodeRenderer(context)
        }

        @Override
        Set<Class<? extends Node>> getNodeTypes() {
            return [HtmlBlock, HtmlInline] as Set
        }

        @Override
        void render(Node node) {
            String literal
            if (node instanceof HtmlBlock) {
                literal = ((HtmlBlock) node).literal
            } else if (node instanceof HtmlInline) {
                literal = ((HtmlInline) node).literal
            } else {
                // Unreachable: the renderer map only dispatches the types from getNodeTypes().
                return
            }

            if (isCommentOnly(literal)) {
                // Emit nothing: the whole literal is HTML comment(s) and whitespace.
                return
            }

            if (isBareLineBreak(literal)) {
                // Emit a fixed, attribute-free <br /> -- never the literal itself.
                context.writer.raw('<br />')
                return
            }

            if (node instanceof HtmlBlock && containsBareBr(literal)) {
                // "<br/>\ntext<br/>more" without a blank line is one HTML block (CommonMark type 7).
                renderBlockWithLineBreaks(literal.trim())
                return
            }

            // Delegate to the core renderer so the literal is escaped exactly as it
            // would be without this customization (escapeHtml(true) stays authoritative).
            coreRenderer.render(node)
        }

        /**
         * Renders a multi-line HTML block that contains bare br tags as one paragraph: each bare br
         * tag anywhere in the text becomes a fixed {@code <br />}; every other character, including
         * attributed or unknown tags, is escaped as text exactly as {@link CoreHtmlNodeRenderer} would.
         */
        private void renderBlockWithLineBreaks(String text) {
            context.writer.line()
            context.writer.tag('p')
            int last = 0
            for (int[] range : bareBrRanges(text)) {
                context.writer.text(text.substring(last, range[0]))
                context.writer.raw('<br />')
                last = range[1]
            }
            context.writer.text(text.substring(last))
            context.writer.tag('/p')
            context.writer.line()
        }

        /**
         * Finds the bare br tags ({@code <br>}, {@code <br/>}, {@code <br />}) in the text that are not
         * part of another tag. A complete tag is skipped as a unit with its quoted attribute values, so a
         * {@code <br>} inside {@code <br title="<br>">} is never reported. This is a linear character scan
         * rather than a regex, so a tag with thousands of attributes cannot overflow the stack, and it
         * never rescans: once a tag turns out to be unterminated the rest of the text is searched for bare
         * br tags in a single pass, so the total work is linear.
         * ponytail: inside such an unterminated tag a quoted {@code <br>} is no longer protected; the output
         * is still the fixed {@code <br />}, never the input, so this is cosmetic, not a safety issue.
         *
         * @return start (inclusive) and end (exclusive) offsets of each bare br tag, in order
         */
        static List<int[]> bareBrRanges(String text) {
            List<int[]> ranges = []
            int length = text.length()
            int i = 0
            while (i < length) {
                if (text.charAt(i) != ('<' as char)) {
                    i++
                    continue
                }
                java.util.regex.Matcher br = BARE_BR.matcher(text).region(i, length)
                if (br.lookingAt()) {
                    ranges << ([i, br.end()] as int[])
                    i = br.end()
                    continue
                }
                int end
                if (text.startsWith('<!--', i)) {
                    // a comment is skipped whole: its contents are neither attributes nor markup
                    int close = text.indexOf('-->', i + 2)
                    end = close < 0 ? UNTERMINATED : close + 3
                } else {
                    end = tagEnd(text, i)
                }
                if (end == UNTERMINATED) {
                    java.util.regex.Matcher rest = BARE_BR.matcher(text).region(i + 1, length)
                    while (rest.find()) {
                        ranges << ([rest.start(), rest.end()] as int[])
                    }
                    break
                }
                if (end <= ABANDONED_BASE) {
                    // not a real tag (comparison text such as "a<b then"): resume at the br it ran into
                    i = ABANDONED_BASE - end
                } else {
                    i = end > i ? end : i + 1
                }
            }
            return ranges
        }

        private static final int UNTERMINATED = -1
        /** tagEnd returns {@code ABANDONED_BASE - p} when the scan ran into a bare br at offset p. */
        private static final int ABANDONED_BASE = -2

        /**
         * Returns the offset just past the tag starting at {@code start}; {@code start} if what follows
         * {@code <} cannot begin a tag; {@link #UNTERMINATED} if no closing {@code >} is found; or
         * {@code ABANDONED_BASE - p} if a bare br tag at offset {@code p} appears inside it, in which case
         * it was comparison text, not a tag. Like an HTML parser, a quote opens a value only right after
         * {@code =}, so an apostrophe in text such as {@code don't} does not swallow what follows.
         */
        private static int tagEnd(String text, int start) {
            int length = text.length()
            int i = start + 1
            if (i >= length) {
                return start
            }
            char first = text.charAt(i)
            if (Character.isLetter(first)) {
                while (i < length && (Character.isLetterOrDigit(text.charAt(i)) || text.charAt(i) == ('-' as char))) {
                    i++
                }
                // a tag name ends at whitespace, '/' or '>'; "a<b," is text
                if (i >= length || !(Character.isWhitespace(text.charAt(i)) || '/>'.indexOf((int) text.charAt(i)) >= 0)) {
                    return start
                }
            } else if ('/!?'.indexOf((int) first) < 0) {
                return start
            }
            char quote = 0
            char prev = 0
            for (; i < length; i++) {
                char c = text.charAt(i)
                if (quote != (char) 0) {
                    if (c == quote) {
                        quote = 0
                    }
                } else if ((c == ('"' as char) || c == ("'" as char)) && prev == ('=' as char)) {
                    quote = c
                } else if (c == ('>' as char)) {
                    return i + 1
                } else if (c == ('<' as char) && BARE_BR.matcher(text).region(i, length).lookingAt()) {
                    return ABANDONED_BASE - i
                }
                if (!Character.isWhitespace(c)) {
                    prev = c
                }
            }
            return UNTERMINATED
        }

        /** Returns {@code true} when the text holds at least one bare br tag outside any other tag. */
        private static boolean containsBareBr(String text) {
            return !bareBrRanges(text).isEmpty()
        }

        /**
         * Returns {@code true} only when the trimmed literal is exactly a bare line break tag:
         * {@code <br>}, {@code <br/>} or {@code <br />} (case-insensitive), with no attributes.
         * Used so authors can break lines inside markdown table cells, where real newlines are
         * impossible. Anything else, e.g. {@code <br onclick=x>}, still falls back to escaping.
         */
        static boolean isBareLineBreak(String literal) {
            return literal != null && BARE_BR.matcher(literal.trim()).matches()
        }

        /**
         * Returns {@code true} only when the trimmed literal is non-empty and consists solely of
         * one or more complete {@code <!-- ... -->} HTML comments separated by optional whitespace,
         * with no other characters present.
         * <p>
         * This is implemented as a plain index scan (no backtracking regex) so that any content
         * outside of a comment -- such as a stray tag following a comment on the same line --
         * correctly causes the whole literal to fall back to escaping instead of being dropped.
         */
        static boolean isCommentOnly(String literal) {
            if (literal == null) {
                return false
            }
            String text = literal.trim()
            if (text.isEmpty()) {
                return false
            }
            int index = 0
            int length = text.length()
            boolean foundAtLeastOneComment = false
            while (index < length) {
                while (index < length && Character.isWhitespace(text.charAt(index))) {
                    index++
                }
                if (index >= length) {
                    break
                }
                if (!text.startsWith('<!--', index)) {
                    return false
                }
                int closeIndex = text.indexOf('-->', index + 4)
                if (closeIndex == -1) {
                    return false
                }
                index = closeIndex + 3
                foundAtLeastOneComment = true
            }
            return foundAtLeastOneComment
        }
    }
}
