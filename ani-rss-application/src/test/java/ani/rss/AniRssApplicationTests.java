package ani.rss;

import ani.rss.util.other.TemplateUtil;
import org.commonmark.node.Node;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

class AniRssApplicationTests {

    @Test
    void mailTest() {
        Parser parser = Parser.builder().build();
        Node document = parser.parse("""
                # 测试
                ## 测试
                ### 测试
                __测试__
                **测试111111111111111111111111111111111111111111111111111**
                """);
        HtmlRenderer renderer = HtmlRenderer.builder().build();
        String render = renderer.render(document);

        Map<String, Object> map = Map.of(
                "render", render,
                "image", "https://fixture.invalid/cover.jpg",
                "mailImage", true
        );

        String html = TemplateUtil.render("mail.html", map);

        assertTrue(html.contains("<h1>测试</h1>"));
        assertTrue(html.contains("https://fixture.invalid/cover.jpg"));
    }

}
