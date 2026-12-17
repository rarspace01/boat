#!/usr/bin/env python3
"""Keeps of Premiumize's API documentation page only the documentation itself (the element with the class "apidoc"),
for the contract test (boat.hoster.PremiumizeContractTest). Premiumize has no current OpenAPI spec: the one on
SwaggerHub is from 2023 and the page calls it the old spec.

Refresh:
    curl -sS https://www.premiumize.me/api -o /tmp/premiumize-api.html
    python3 -I scripts/trim-premiumize-docs.py /tmp/premiumize-api.html src/test/resources/premiumize-api-docs.html
"""
import sys
from html.parser import HTMLParser

VOID = {"area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "source", "track", "wbr"}


class ApiDoc(HTMLParser):
    """Finds where the first element with the class apidoc starts and where its end tag starts (offsets into the page)."""

    def __init__(self, page):
        super().__init__(convert_charrefs=False)
        self.line_starts = [0]
        for line in page.splitlines(keepends=True):
            self.line_starts.append(self.line_starts[-1] + len(line))
        self.depth = 0
        self.start = None
        self.end = None

    def position(self):
        line, column = self.getpos()
        return self.line_starts[line - 1] + column

    def handle_starttag(self, tag, attrs):
        if self.end is not None or tag in VOID:
            return
        if self.start is None:
            if "apidoc" in (dict(attrs).get("class") or "").split():
                self.start = self.position()
                self.depth = 1
        else:
            self.depth += 1

    def handle_endtag(self, tag):
        if self.start is None or self.end is not None or tag in VOID:
            return
        self.depth -= 1
        if self.depth == 0:
            self.end = self.position()


def main(source, target):
    with open(source, encoding="utf-8") as f:
        page = f.read()
    parser = ApiDoc(page)
    parser.feed(page)
    if parser.start is None or parser.end is None:
        sys.exit("no element with the class apidoc found")
    end = page.index(">", parser.end) + 1
    with open(target, "w", encoding="utf-8") as f:
        f.write("<!-- https://www.premiumize.me/api, trimmed by scripts/trim-premiumize-docs.py -->\n")
        f.write(page[parser.start:end])
        f.write("\n")


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
