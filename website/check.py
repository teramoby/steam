"""Check the two published pages and their local destinations."""
from html.parser import HTMLParser
import json
from pathlib import Path
import struct
from urllib.parse import urlsplit, unquote
from urllib.robotparser import RobotFileParser
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parent
BASE = "https://steam.speedle.io"
REPOSITORY = "https://github.com/teramoby/steam"
ANALYTICS_TOKEN = "4e418c902b8b40a58a248a5183194513"


class Page(HTMLParser):
    def __init__(self, source):
        super().__init__()
        self.ids = set()
        self.copy_targets = []
        self.snippets = {}
        self.current_snippet = None
        self.links = []
        self.beta_labels = []
        self.in_beta = False
        self.metadata = {}
        self.canonical = None
        self.language = None
        self.structured_data = []
        self.json_buffer = None
        self.beacons = []
        self.feed(source)

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        if tag == "html":
            self.language = attrs.get("lang")
        if tag == "meta":
            self.metadata[attrs.get("name", attrs.get("property"))] = attrs.get("content")
        if tag == "link" and attrs.get("rel") == "canonical":
            assert self.canonical is None, "Multiple canonical URLs"
            self.canonical = attrs.get("href")
        if tag == "script" and attrs.get("type") == "application/ld+json":
            self.json_buffer = []
        if tag == "script" and "data-cf-beacon" in attrs:
            assert attrs.get("src") == "https://static.cloudflareinsights.com/beacon.min.js"
            self.beacons.append(json.loads(attrs["data-cf-beacon"]))
        if "steam-beta" in attrs.get("class", "").split():
            self.in_beta = True
        if tag == "button" and "data-copy-target" in attrs:
            self.copy_targets.append(attrs["data-copy-target"])
        if tag == "code" and "id" in attrs:
            self.current_snippet = attrs["id"]
            self.snippets[self.current_snippet] = ""
        if "id" in attrs:
            assert attrs["id"] not in self.ids, "Duplicate element ID"
            self.ids.add(attrs["id"])
        for attribute in ("href", "src"):
            if attrs.get(attribute):
                self.links.append(attrs[attribute])

    def handle_data(self, data):
        if self.current_snippet is not None:
            self.snippets[self.current_snippet] += data
        if self.json_buffer is not None:
            self.json_buffer.append(data)
        if self.in_beta and data.strip():
            self.beta_labels.append(data.strip())

    def handle_endtag(self, tag):
        if tag == "code":
            self.current_snippet = None
        if tag == "script" and self.json_buffer is not None:
            self.structured_data.append(json.loads("".join(self.json_buffer)))
            self.json_buffer = None
        if tag == "small":
            self.in_beta = False


expected_pages = {"index.html": (BASE + "/", "en"), "zh/index.html": (BASE + "/zh/", "zh-CN")}
installation = {}
for relative, (canonical, language) in expected_pages.items():
    source = (ROOT / relative).read_text()
    page = Page(source)
    assert page.beta_labels == ["Beta", "Beta"]
    for target in page.copy_targets:
        assert page.snippets.get(target, "").strip(), f"Empty copy target {target} on {relative}"
    install_ids = ("install-code", "source-code", "run-code")
    assert all(page.copy_targets.count(target) == 1 for target in install_ids)
    installation[language] = [page.snippets[target] for target in install_ids]
    assert "brew install teramoby/steam/steam" in page.snippets["install-code"].splitlines()
    assert "sh scripts/install.sh" in page.snippets["source-code"].splitlines()
    assert 'https://github.com/teramoby/steam' in source
    assert 'https://steam.speedle.io' in source
    assert page.canonical == canonical
    assert page.language == language
    assert page.metadata["description"]
    assert page.metadata["og:url"] == canonical
    assert page.metadata["og:site_name"] == "Speedle Steam"
    assert page.metadata["og:image"] == BASE + "/assets/social-card.png"
    assert page.metadata["twitter:image"] == page.metadata["og:image"]
    assert page.metadata["twitter:card"] == "summary_large_image"
    assert "noindex" not in page.metadata["robots"]
    assert page.beacons == [{"token": ANALYTICS_TOKEN}], "Expected one Steam-specific beacon"
    assert len(page.structured_data) == 1
    graph = page.structured_data[0]["@graph"]
    webpage = next(item for item in graph if item["@type"] == "WebPage")
    software = next(item for item in graph if "SoftwareApplication" in item["@type"])
    assert webpage["url"] == canonical and webpage["inLanguage"] == language
    assert webpage["description"] == page.metadata["description"]
    assert software["codeRepository"] == REPOSITORY
    assert software["license"] == "https://www.apache.org/licenses/LICENSE-2.0"
    for link in page.links:
        parsed = urlsplit(link)
        if parsed.scheme or parsed.netloc:
            assert parsed.scheme in ("https", "mailto"), link
            continue
        target = ROOT / unquote(parsed.path.lstrip("/")) if parsed.path else ROOT / relative
        if target.is_dir():
            target /= "index.html"
        assert target.is_file(), f"Missing local destination {link} on {relative}"
        if parsed.fragment:
            target_page = page if target == ROOT / relative else Page(target.read_text())
            assert parsed.fragment in target_page.ids, f"Missing anchor {link}"
assert installation["en"] == installation["zh-CN"], "Bilingual installation commands differ"
assert (ROOT / "CNAME").read_text().strip() == "steam.speedle.io"
ns = {"s": "http://www.sitemaps.org/schemas/sitemap/0.9", "x": "http://www.w3.org/1999/xhtml"}
sitemap = ElementTree.parse(ROOT / "sitemap.xml").getroot()
urls = {node.find("s:loc", ns).text for node in sitemap.findall("s:url", ns)}
assert urls == {url for url, language in expected_pages.values()}
alternates = {"en": BASE + "/", "zh-CN": BASE + "/zh/", "x-default": BASE + "/"}
for node in sitemap.findall("s:url", ns):
    assert {link.attrib["hreflang"]: link.attrib["href"] for link in node.findall("x:link", ns)} == alternates
robots = RobotFileParser()
robots.parse((ROOT / "robots.txt").read_text().splitlines())
assert BASE + "/sitemap.xml" in robots.site_maps()
for url in urls:
    assert robots.can_fetch("Googlebot", url) and robots.can_fetch("OAI-SearchBot", url)
    assert url in (ROOT / "llms.txt").read_text()
image = (ROOT / "assets/social-card.png").read_bytes()
assert image[:8] == b"\x89PNG\r\n\x1a\n" and struct.unpack(">II", image[16:24]) == (1200, 630)
assert not (ROOT / "__social-card-preview.html").exists(), "Do not publish the image-rendering preview"
print("Bilingual destinations, SEO, structured data, sitemap, AI summary and dedicated analytics checked.")
