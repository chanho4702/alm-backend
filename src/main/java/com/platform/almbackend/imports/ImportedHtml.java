package com.platform.almbackend.imports;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.safety.Cleaner;
import org.jsoup.safety.Safelist;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * 외부에서 가져온 본문의 마지막 관문 — 화면(TipTap)이 쓰는 태그만 남기고 나머지는 버린다. 변환은 이관 엔진이 하지만,
 * 저장하는 쪽이 한 번 더 거른다: 엔진 변환의 빈틈이 그대로 저장형 XSS가 되지 않게.
 */
public final class ImportedHtml {
    private static final Safelist ALLOWED = new Safelist()
            .addTags("p", "br", "strong", "em", "s", "code", "pre", "blockquote", "ul", "ol", "li", "hr", "h2", "h3",
                    "a", "span", "img", "table", "thead", "tbody", "tr", "th", "td")
            .addAttributes("a", "href")
            .addAttributes("code", "class")
            .addAttributes("ol", "start")
            .addAttributes("ul", "data-type")
            .addAttributes("li", "data-type", "data-checked")
            .addAttributes("span", "data-type", "data-id", "data-label", "class")
            .addAttributes("img", "src", "alt")
            .addAttributes("th", "colspan", "rowspan")
            .addAttributes("td", "colspan", "rowspan");

    private static final Pattern HREF =
            Pattern.compile("(?i)^(https?://|mailto:)\\S+$|^/alm/browse/[A-Z][A-Z0-9_-]*-\\d+$");
    private static final Pattern INLINE_IMAGE = Pattern.compile("^/api/alm/attachments/[1-9]\\d{0,18}/inline$");
    private static final Pattern LANGUAGE = Pattern.compile("^language-[a-z0-9+#-]{1,30}$");
    private static final Pattern USER_ID = Pattern.compile("^[1-9]\\d{0,18}$");
    private static final Pattern SPAN_COUNT = Pattern.compile("^[1-9]\\d?$");
    private static final Set<String> CHECKED = Set.of("true", "false");

    private ImportedHtml() {}

    public static String sanitize(String html) {
        if (html == null || html.isBlank()) return "";
        Document clean = new Cleaner(ALLOWED).clean(Jsoup.parseBodyFragment(html));
        clean.outputSettings().prettyPrint(false);
        for (Element a : clean.select("a")) {
            if (!HREF.matcher(a.attr("href").trim()).matches()) a.unwrap();
        }
        for (Element img : clean.select("img")) {
            if (!INLINE_IMAGE.matcher(img.attr("src")).matches()) img.remove();
        }
        for (Element code : clean.select("code[class]")) {
            if (!LANGUAGE.matcher(code.className()).matches()) code.removeAttr("class");
        }
        for (Element ol : clean.select("ol[start]")) {
            if (!ol.attr("start").matches("\\d{1,6}")) ol.removeAttr("start");
        }
        for (Element span : clean.select("span")) {
            boolean mention = "mention".equals(span.attr("data-type")) && USER_ID.matcher(span.attr("data-id")).matches();
            if (mention) span.attr("class", "user-mention");
            else span.unwrap();
        }
        for (Element ul : clean.select("ul[data-type]")) {
            if (!"taskList".equals(ul.attr("data-type"))) ul.removeAttr("data-type");
        }
        for (Element li : clean.select("li[data-type], li[data-checked]")) {
            if (!"taskItem".equals(li.attr("data-type")) || !CHECKED.contains(li.attr("data-checked"))) {
                li.removeAttr("data-type");
                li.removeAttr("data-checked");
            }
        }
        for (Element cell : clean.select("th, td")) {
            for (String attr : new String[] {"colspan", "rowspan"}) {
                if (cell.hasAttr(attr) && !SPAN_COUNT.matcher(cell.attr(attr)).matches()) cell.removeAttr(attr);
            }
        }
        return clean.body().html();
    }
}
