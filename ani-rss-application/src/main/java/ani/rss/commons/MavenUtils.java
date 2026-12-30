package ani.rss.commons;

import cn.hutool.core.io.resource.ResourceUtil;
import cn.hutool.core.util.XmlUtil;
import org.w3c.dom.Element;

import java.io.File;

/** Read the packaged manifest or the local Maven project when running from classes. */
public final class MavenUtils {
    private static final String VERSION = localVersion();

    private MavenUtils() {}

    public static String getVersion() {
        return VERSION;
    }

    public static String getBuildInfo() {
        if (MavenUtils.class.getResource("/build_info") == null) return "";
        return ResourceUtil.readUtf8Str("build_info").strip();
    }

    private static String localVersion() {
        String version = MavenUtils.class.getPackage().getImplementationVersion();
        if (version != null && !version.isBlank()) return version;

        File pom = new File("pom.xml");
        if (!pom.isFile()) return "unknown";
        Element project = XmlUtil.readXML(pom).getDocumentElement();
        Element tag = XmlUtil.getElement(project, "version");
        if (tag == null) {
            Element parent = XmlUtil.getElement(project, "parent");
            if (parent != null) tag = XmlUtil.getElement(parent, "version");
        }
        return tag == null ? "unknown" : tag.getTextContent().trim();
    }
}
