"""Check the two published pages and their local destinations."""
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import urlsplit, unquote

ROOT = Path(__file__).resolve().parent


class Page(HTMLParser):
    def __init__(self, source):
        super().__init__()
        self.ids = set()
        self.links = []
        self.beta_labels = []
        self.in_beta = False
        self.feed(source)

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        if "steam-beta" in attrs.get("class", "").split():
            self.in_beta = True
        if "id" in attrs:
            assert attrs["id"] not in self.ids, "Duplicate element ID"
            self.ids.add(attrs["id"])
        for attribute in ("href", "src"):
            if attrs.get(attribute):
                self.links.append(attrs[attribute])

    def handle_data(self, data):
        if self.in_beta and data.strip():
            self.beta_labels.append(data.strip())

    def handle_endtag(self, tag):
        if tag == "small":
            self.in_beta = False


for relative in ("index.html", "zh/index.html"):
    source = (ROOT / relative).read_text()
    page = Page(source)
    assert page.beta_labels == ["Beta", "Beta"]
    assert 'https://github.com/teramoby/steam' in source
    assert 'https://steam.speedle.io' in source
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
assert (ROOT / "CNAME").read_text().strip() == "steam.speedle.io"
print("English and Chinese website links, assets, anchors and domain checked.")
