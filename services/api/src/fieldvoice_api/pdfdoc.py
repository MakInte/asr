"""A small PDF writer for reports (plan 5.2): text, rules, shaded boxes and photos, nothing else.

No dependency and no network: the standard Helvetica fonts (which every PDF reader has, so nothing is
embedded), JPEG photos passed through as they are (DCTDecode), and 8-bit grey or RGB PNGs passed through
with their PNG predictors (FlateDecode). Anything else (WebP, PNG with alpha or a palette, a file that
isn't what it says) is refused with `ImageError` so the caller can say the photo is not shown.

Output is deterministic: the same calls give the same bytes, so reports can be checked against golden
files. Text is Latin-1 (WinAnsi); other characters become `?`.

`Flow` lays content out top to bottom on US Letter pages with page breaks, repeated table headings and
a footer on every page.
"""

from __future__ import annotations

import hashlib
import struct
import zlib
from dataclasses import dataclass, field
from datetime import datetime, timezone

W, H = 612.0, 792.0          # US Letter, points
MARGIN = 54.0

# Advance widths (1/1000 em) of ASCII 32..126 in the standard Helvetica and Helvetica-Bold (Adobe AFM).
_HELV = [278, 278, 355, 556, 556, 889, 667, 191, 333, 333, 389, 584, 278, 333, 278, 278] + [556] * 10 + [
    278, 278, 584, 584, 584, 556, 1015, 667, 667, 722, 722, 667, 611, 778, 722, 278, 500, 667, 556, 833, 722,
    778, 667, 778, 722, 667, 611, 722, 667, 944, 667, 667, 611, 278, 278, 278, 469, 556, 333, 556, 556, 500,
    556, 556, 278, 556, 556, 222, 222, 500, 222, 833, 556, 556, 556, 556, 333, 500, 278, 556, 500, 722, 500,
    500, 500, 334, 260, 334, 584]
_BOLD = [278, 333, 474, 556, 556, 889, 722, 238, 333, 333, 389, 584, 278, 333, 278, 278] + [556] * 10 + [
    333, 333, 584, 584, 584, 611, 975, 722, 722, 722, 722, 667, 611, 778, 722, 278, 556, 722, 611, 833, 722,
    778, 667, 778, 722, 667, 611, 722, 667, 944, 667, 667, 611, 333, 278, 333, 584, 556, 333, 556, 611, 556,
    611, 556, 333, 611, 611, 278, 278, 556, 278, 889, 611, 611, 611, 611, 389, 556, 333, 611, 556, 778, 556,
    556, 500, 389, 280, 389, 584]
assert len(_HELV) == len(_BOLD) == 95


class ImageError(ValueError):
    pass


def width(s: str, size: float, bold: bool = False) -> float:
    table = _BOLD if bold else _HELV
    return sum(table[o - 32] if 32 <= (o := ord(c)) < 127 else 556 for c in s) * size / 1000


def _latin(s: str) -> bytes:
    return s.encode("cp1252", errors="replace")


def _str(s: str) -> bytes:
    b = _latin(s)
    return b"(" + b.replace(b"\\", b"\\\\").replace(b"(", b"\\(").replace(b")", b"\\)").replace(b"\r", b" ") \
        .replace(b"\n", b" ") + b")"


def _num(v: float) -> bytes:
    return (f"{v:.2f}".rstrip("0").rstrip(".") or "0").encode()


def wrap(s: str, size: float, room: float, bold: bool = False) -> list[str]:
    """Lines of s that each fit in `room` points; a word longer than a line is cut."""
    out: list[str] = []
    for para in (s or "").split("\n"):
        line = ""
        for word in para.split(" "):
            cand = f"{line} {word}" if line else word
            if width(cand, size, bold) <= room:
                line = cand
                continue
            if line:
                out.append(line)
            while width(word, size, bold) > room and len(word) > 1:
                cut = len(word)
                while cut > 1 and width(word[:cut], size, bold) > room:
                    cut -= 1
                out.append(word[:cut])
                word = word[cut:]
            line = word
        out.append(line)
    return out


@dataclass
class Image:
    w: int
    h: int
    dict_: bytes
    data: bytes

    @classmethod
    def read(cls, data: bytes, content_type: str) -> Image:
        if content_type == "image/jpeg":
            return cls._jpeg(data)
        if content_type == "image/png":
            return cls._png(data)
        raise ImageError(f"{content_type} is not shown in PDFs")

    @classmethod
    def _jpeg(cls, data: bytes) -> Image:
        if data[:2] != b"\xff\xd8":
            raise ImageError("not a JPEG")
        i = 2
        while i + 4 <= len(data):
            if data[i] != 0xFF:
                raise ImageError("broken JPEG")
            marker = data[i + 1]
            if marker in (0xD8, 0x01) or 0xD0 <= marker <= 0xD7:
                i += 2
                continue
            seg = struct.unpack(">H", data[i + 2:i + 4])[0]
            if marker in (0xC0, 0xC1, 0xC2):
                if i + 10 > len(data):
                    break
                bits, h, w, n = struct.unpack(">BHHB", data[i + 4:i + 10])
                if bits != 8 or n not in (1, 3) or not w or not h:
                    raise ImageError("only 8-bit grey or colour JPEGs are shown")
                space = b"/DeviceGray" if n == 1 else b"/DeviceRGB"
                return cls(w, h, b"/ColorSpace " + space + b" /BitsPerComponent 8 /Filter /DCTDecode", data)
            if marker in (0xD9, 0xDA):
                break
            i += 2 + seg
        raise ImageError("JPEG without a readable frame header")

    @classmethod
    def _png(cls, data: bytes) -> Image:
        if data[:8] != b"\x89PNG\r\n\x1a\n":
            raise ImageError("not a PNG")
        i, ihdr, idat = 8, None, []
        while i + 8 <= len(data):
            n, kind = struct.unpack(">I4s", data[i:i + 8])
            body = data[i + 8:i + 8 + n]
            if kind == b"IHDR":
                ihdr = struct.unpack(">IIBBBBB", body)
            elif kind == b"IDAT":
                idat.append(body)
            elif kind == b"IEND":
                break
            i += 12 + n
        if ihdr is None or not idat:
            raise ImageError("broken PNG")
        w, h, depth, ctype, _, _, interlace = ihdr
        if depth != 8 or ctype not in (0, 2) or interlace:
            raise ImageError("only 8-bit grey or RGB PNGs without transparency are shown")
        colors = 1 if ctype == 0 else 3
        space = b"/DeviceGray" if colors == 1 else b"/DeviceRGB"
        return cls(w, h, b"/ColorSpace " + space + b" /BitsPerComponent 8 /Filter /FlateDecode /DecodeParms << "
                   b"/Predictor 15 /Colors " + str(colors).encode() + b" /BitsPerComponent 8 /Columns "
                   + str(w).encode() + b" >>", b"".join(idat))


@dataclass
class Page:
    ops: list[bytes] = field(default_factory=list)
    images: list[Image] = field(default_factory=list)

    def text(self, x: float, y: float, s: str, size: float = 10, bold: bool = False, grey: float = 0) -> None:
        font = b"/F2" if bold else b"/F1"
        self.ops.append(b"BT %s %s Tf %s g %s %s Td %s Tj ET" % (
            font, _num(size), _num(grey), _num(x), _num(y), _str(s)))

    def rule(self, x1: float, y1: float, x2: float, y2: float, grey: float = 0.6, lw: float = 0.5) -> None:
        self.ops.append(b"%s G %s w %s %s m %s %s l S" % (_num(grey), _num(lw), _num(x1), _num(y1), _num(x2),
                                                           _num(y2)))

    def box(self, x: float, y: float, w: float, h: float, grey: float = 0.92) -> None:
        self.ops.append(b"%s g %s %s %s %s re f" % (_num(grey), _num(x), _num(y), _num(w), _num(h)))

    def image(self, img: Image, x: float, y: float, w: float, h: float) -> None:
        self.images.append(img)
        self.ops.append(b"q %s 0 0 %s %s %s cm /Im%d Do Q" % (_num(w), _num(h), _num(x), _num(y), len(self.images)))


class Document:
    def __init__(self, title: str, made: datetime):
        self.title, self.made, self.pages = title, made.astimezone(timezone.utc), []

    def page(self) -> Page:
        p = Page()
        self.pages.append(p)
        return p

    def bytes(self) -> bytes:
        objs: list[bytes] = []

        def add(b: bytes) -> int:
            objs.append(b)
            return len(objs)

        catalog = add(b"")              # filled in below
        pages_ref = add(b"")
        f1 = add(b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>")
        f2 = add(b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>")
        kids = []
        for p in self.pages:
            xobjs = []
            for n, img in enumerate(p.images, 1):
                ref = add(b"<< /Type /XObject /Subtype /Image /Width %d /Height %d %s /Length %d >>\nstream\n"
                          % (img.w, img.h, img.dict_, len(img.data)) + img.data + b"\nendstream")
                xobjs.append(b"/Im%d %d 0 R" % (n, ref))
            content = zlib.compress(b"\n".join(p.ops), 9)
            cref = add(b"<< /Length %d /Filter /FlateDecode >>\nstream\n" % len(content) + content + b"\nendstream")
            res = b"<< /Font << /F1 %d 0 R /F2 %d 0 R >>" % (f1, f2) + (
                b" /XObject << " + b" ".join(xobjs) + b" >>" if xobjs else b"") + b" >>"
            kids.append(add(b"<< /Type /Page /Parent %d 0 R /MediaBox [0 0 612 792] /Resources %s /Contents %d 0 R >>"
                            % (pages_ref, res, cref)))
        objs[catalog - 1] = b"<< /Type /Catalog /Pages %d 0 R >>" % pages_ref
        objs[pages_ref - 1] = b"<< /Type /Pages /Kids [%s] /Count %d >>" % (
            b" ".join(b"%d 0 R" % k for k in kids), len(kids))
        stamp = self.made.strftime("D:%Y%m%d%H%M%SZ").encode()
        info = add(b"<< /Title %s /Producer (Birdseye) /CreationDate (%s) >>" % (_str(self.title), stamp))

        out = bytearray(b"%PDF-1.4\n%\xe2\xe3\xcf\xd3\n")
        offsets = []
        for n, body in enumerate(objs, 1):
            offsets.append(len(out))
            out += b"%d 0 obj\n" % n + body + b"\nendobj\n"
        xref = len(out)
        out += b"xref\n0 %d\n0000000000 65535 f \n" % (len(objs) + 1)
        out += b"".join(b"%010d 00000 n \n" % o for o in offsets)
        fid = hashlib.sha256(bytes(out)).hexdigest()[:32].encode()
        out += b"trailer\n<< /Size %d /Root %d 0 R /Info %d 0 R /ID [<%s> <%s>] >>\nstartxref\n%d\n%%%%EOF\n" % (
            len(objs) + 1, catalog, info, fid, fid, xref)
        return bytes(out)


class Flow:
    """Top-to-bottom layout over pages, with a footer and an optional banner on each."""

    def __init__(self, doc: Document, footer: str, banner: str = ""):
        self.doc, self.footer, self.banner = doc, footer, banner
        self.left, self.right = MARGIN, W - MARGIN
        self.page: Page | None = None
        self.y = 0.0

    @property
    def room(self) -> float:
        return self.right - self.left

    def new_page(self) -> None:
        self.page = self.doc.page()
        self.y = H - MARGIN
        if self.banner:
            self.page.box(0, H - 26, W, 26, grey=0.15)
            self.page.text(self.left, H - 17, self.banner, 10, bold=True, grey=1)
            self.y -= 8

    def need(self, height: float) -> None:
        if self.page is None or self.y - height < MARGIN + 18:
            self.new_page()

    def space(self, h: float) -> None:
        self.y -= h

    def heading(self, s: str, size: float = 14) -> None:
        self.need(size * 2.6)
        self.y -= size * 1.4
        self.page.text(self.left, self.y, s, size, bold=True)
        self.y -= size * 0.6
        self.page.rule(self.left, self.y, self.right, self.y)
        self.y -= 6

    def para(self, s: str, size: float = 10, bold: bool = False, grey: float = 0) -> None:
        for line in wrap(s, size, self.room, bold):
            self.need(size * 1.35)
            self.y -= size * 1.35
            self.page.text(self.left, self.y, line, size, bold, grey)

    def pairs(self, rows: list[tuple[str, str]], size: float = 10, key_w: float = 150) -> None:
        for k, v in rows:
            lines = wrap(v, size, self.room - key_w)
            self.need(size * 1.35 * len(lines))
            for i, line in enumerate(lines):
                self.y -= size * 1.35
                if i == 0:
                    self.page.text(self.left, self.y, k, size, bold=True)
                self.page.text(self.left + key_w, self.y, line, size)

    def table(self, headings: list[str], rows: list[list[str]], widths: list[float], size: float = 8.5,
              right: frozenset[int] = frozenset()) -> None:
        """widths are shares of the line; columns in `right` are right-aligned (numbers)."""
        total = sum(widths)
        cols = [w / total * self.room for w in widths]
        line_h = size * 1.3

        def draw(cells: list[str], bold: bool, shade: bool) -> None:
            wrapped = [wrap(c, size, cw - 6, bold) for c, cw in zip(cells, cols)]
            h = max(len(w) for w in wrapped) * line_h + 4
            if self.page is None or self.y - h < MARGIN + 18:
                self.new_page()
                if not bold:
                    draw(headings, True, True)
            if shade:
                self.page.box(self.left, self.y - h, self.room, h)
            x = self.left
            for i, (lines, cw) in enumerate(zip(wrapped, cols)):
                for j, line in enumerate(lines):
                    tx = x + cw - 3 - width(line, size, bold) if i in right else x + 3
                    self.page.text(tx, self.y - 2 - (j + 1) * line_h + size * 0.25, line, size, bold)
                x += cw
            self.y -= h
            self.page.rule(self.left, self.y, self.right, self.y, grey=0.8, lw=0.3)

        self.need(line_h * 3 + 8)
        draw(headings, True, True)
        for r in rows:
            draw(r, False, False)
        self.y -= 6

    def finish(self) -> bytes:
        n = len(self.doc.pages)
        for i, p in enumerate(self.doc.pages, 1):
            p.rule(self.left, MARGIN - 4, self.right, MARGIN - 4, grey=0.8, lw=0.3)
            p.text(self.left, MARGIN - 16, self.footer, 7.5, grey=0.35)
            label = f"Page {i} of {n}"
            p.text(self.right - width(label, 7.5), MARGIN - 16, label, 7.5, grey=0.35)
        return self.doc.bytes()
