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
        /**
         * Tokenizes a complete HTML tag, respecting quoted attribute values, so a "&lt;br&gt;" inside
         * {@code <br title="<br>">} is never mistaken for a tag of its own. Group 1 is set only when the
         * whole tag is a bare br; any other complete tag matches without it and stays escaped text.
         */
        private static final java.util.regex.Pattern TAG_TOKEN =
                ~/(?i)(<br\s*\/?>)|<[a-z\/!?][^>"']*(?:(?:"[^"]*"|'[^']*')[^>"']*)*>/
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
            java.util.regex.Matcher matcher = TAG_TOKEN.matcher(text)
            int last = 0
            while (matcher.find()) {
                if (matcher.group(1) != null) {
                    context.writer.text(text.substring(last, matcher.start()))
                    context.writer.raw('<br />')
                    last = matcher.end()
                }
            }
            context.writer.text(text.substring(last))
            context.writer.tag('/p')
            context.writer.line()
        }

        /** Returns {@code true} when the text holds at least one complete, attribute-free br tag. */
        private static boolean containsBareBr(String text) {
            java.util.regex.Matcher matcher = TAG_TOKEN.matcher(text)
            while (matcher.find()) {
                if (matcher.group(1) != null) {
                    return true
                }
            }
            return false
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
