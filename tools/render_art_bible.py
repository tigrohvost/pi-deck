"""Render the illustrated Russian art bible from its Markdown and Android assets."""

import os
import re
import xml.etree.ElementTree as Xml
from dataclasses import dataclass
from pathlib import Path

from PIL import Image
from reportlab.graphics import renderPDF
from reportlab.graphics.shapes import Drawing, Group
from reportlab.graphics.svgpath import SvgPath
from reportlab.lib.colors import HexColor
from reportlab.lib.pagesizes import A4, landscape
from reportlab.lib.utils import ImageReader
from reportlab.pdfbase import pdfmetrics
from reportlab.pdfbase.ttfonts import TTFont
from reportlab.pdfgen import canvas


ROOT = Path(__file__).resolve().parents[1]
GUIDE = ROOT / 'docs/art-bible.ru.md'
SHOTS = ROOT / 'docs/screenshots'
ANDROID = ROOT / 'app/src/main'
OUTPUT = ROOT / 'output/pdf/pi-deck-art-bible.ru.pdf'
WIDTH, HEIGHT = 900, 636
MARGIN, EDGE = 44, 856
PAPER, INK, SUB, RULE = '#ECEFF4', '#2E3440', '#4C566A', '#BFC8D4'
PALE = '#D8DEE9'
SANS, BOLD, MONO, MONOB = 'DeckSans', 'DeckBold', 'DeckMono', 'DeckMonoBold'


def plain(value):
    value = re.sub(r'\[([^]]+)]\([^)]*\)', r'\1', value)
    return value.replace('`', '').replace('**', '').strip()


def paragraph(source):
    return plain(source.strip().split('\n\n')[0])


def rows(source):
    lines = [line.strip('|').split('|') for line in source.splitlines()
             if line.startswith('|') and not re.fullmatch(r'[| :\-]+', line)]
    return [[plain(cell) for cell in line] for line in lines]


def bullets(source):
    return re.findall(r'^- \*\*(.+?)\*\* (.+)$', source, re.M)


@dataclass
class Spread:
    number: str
    title: str
    intro: str
    parts: dict

    def body(self, title):
        return paragraph(self.parts[title])


def read_guide():
    source = GUIDE.read_text(encoding='utf-8')
    metadata = re.search(r'Редакция (\d+) · (.+?) · Основа: Android-приложение `([^`]+)`', source)
    numbered = re.split(r'^## (\d{2})\. (.+)$', source, flags=re.M)[1:]
    spreads = []
    for number, title, body in zip(numbered[::3], numbered[1::3], numbered[2::3]):
        parts = re.split(r'^### (.+)$', body, flags=re.M)
        spreads.append(Spread(number, title, paragraph(parts[0]), dict(zip(parts[1::2], parts[2::2]))))
    return spreads, metadata.groups()


def palettes():
    source = (ANDROID / 'java/dev/pideck/app/ui/Palette.java').read_text(encoding='utf-8')
    params = re.search(r'private Palette\((.*?)\)\s*\{', source, re.S).group(1)
    keys = re.findall(r'\bint (\w+)', params)
    output = []
    for name in ('nord', 'deck'):
        body = re.search(r'public static Palette ' + name + r'\(\).*?new Palette\((.*?)\);', source, re.S).group(1)
        literals = re.findall(r'0x([0-9A-F]{8})\b', body)
        output.append(dict(zip(keys, ['#' + argb[2:] for argb in literals], strict=True)))
    return output


def register_fonts():
    fontdir = Path(os.environ.get('DECK_FONT_DIR', '/usr/share/fonts/truetype/dejavu'))
    for name, filename in [(SANS, 'DejaVuSans'), (BOLD, 'DejaVuSans-Bold'),
                           (MONO, 'DejaVuSansMono'), (MONOB, 'DejaVuSansMono-Bold')]:
        pdfmetrics.registerFont(TTFont(name, str(fontdir / (filename + '.ttf'))))


def mix(first, second, ratio):
    channels = [round(int(first[start:start + 2], 16) * (1 - ratio) + int(second[start:start + 2], 16) * ratio)
                for start in (1, 3, 5)]
    return '#%02x%02x%02x' % tuple(channels)


class Book:
    def __init__(self, output, spreads, metadata, themes):
        self.spreads = spreads
        self.edition, self.date, self.version = metadata
        self.nord, self.deck = themes
        self.page_size = landscape(A4)
        self.canvas = canvas.Canvas(str(output), pagesize=self.page_size, pageCompression=1, invariant=1, lang='ru-RU')
        self.canvas.setTitle('π//DECK · Арт-библия')
        self.canvas.setAuthor('π//DECK')
        self.canvas.setCreator('π//DECK · Атлас интерфейса')
        self.canvas.setSubject(f'Визуальная система Android-приложения {self.version}; {self.date}')
        months = 'января февраля марта апреля мая июня июля августа сентября октября ноября декабря'.split()
        day, month, year = self.date.split()
        self.canvas.setDateFormatter(lambda *_: f'D:{year}{months.index(month) + 1:02d}{int(day):02d}120000Z')

    def box(self, left, top, width, height, fill, stroke=None, radius=0, weight=0.8):
        draw = self.canvas
        draw.setLineWidth(weight)
        if fill:
            draw.setFillColor(HexColor(fill))
        if stroke:
            draw.setStrokeColor(HexColor(stroke))
        draw.roundRect(left, HEIGHT - top - height, width, height, radius,
                       stroke=int(bool(stroke)), fill=int(bool(fill)))

    def line(self, left, top, right, bottom, color, weight=0.8):
        draw = self.canvas
        draw.setStrokeColor(HexColor(color))
        draw.setLineWidth(weight)
        draw.line(left, HEIGHT - top, right, HEIGHT - bottom)

    def dot(self, left, top, radius, fill, stroke=None):
        draw = self.canvas
        if fill:
            draw.setFillColor(HexColor(fill))
        if stroke:
            draw.setStrokeColor(HexColor(stroke))
        draw.setLineWidth(1)
        draw.circle(left, HEIGHT - top, radius, fill=int(bool(fill)), stroke=int(bool(stroke)))

    def polygon(self, points, fill):
        draw = self.canvas
        path = draw.beginPath()
        path.moveTo(points[0][0], HEIGHT - points[0][1])
        for left, top in points[1:]:
            path.lineTo(left, HEIGHT - top)
        path.close()
        draw.setFillColor(HexColor(fill))
        draw.drawPath(path, fill=1, stroke=0)

    def text(self, left, top, value, size=13, color=INK, font=SANS, align='left', tracking=0):
        width = pdfmetrics.stringWidth(value, font, size) + max(0, len(value) - 1) * tracking
        offset = {'left': 0, 'center': width / 2, 'right': width}[align]
        draw = self.canvas.beginText(left - offset, HEIGHT - top - size * .80)
        draw.setFont(font, size)
        draw.setFillColor(HexColor(color))
        draw.setCharSpace(tracking)
        draw.textOut(value)
        self.canvas.drawText(draw)

    def para(self, left, top, width, value, size=12.8, leading=18.2, color=SUB, font=SANS, limit=None):
        words = plain(value).split()
        lines, current = [], ''
        for word in words:
            trial = (current + ' ' + word).strip()
            if current and pdfmetrics.stringWidth(trial, font, size) > width:
                lines.append(current)
                current = word
            else:
                current = trial
        if current:
            lines.append(current)
        end = top + leading * len(lines)
        if limit is not None and end > limit + .1:
            raise ValueError(f'Page {self.canvas.getPageNumber()}: text ends at {end:.1f}, limit {limit}: {value[:65]}')
        for index, line in enumerate(lines):
            self.text(left, top + index * leading, line, size, color, font)
        return end

    def label(self, left, top, value, color=SUB, size=9, align='left'):
        self.text(left, top, value.upper(), size, color, MONOB, align, .65)

    def start(self, spread, dark=False, cover=False):
        self.canvas.scale(self.page_size[0] / WIDTH, self.page_size[1] / HEIGHT)
        self.canvas.bookmarkPage('page' + spread.number)
        self.canvas.addOutlineEntry(f'{spread.number}  {spread.title}', 'page' + spread.number)
        self.bg, self.fg = (INK, PAPER) if dark else (PAPER, INK)
        self.soft, self.rule = (PALE, SUB) if dark else (SUB, RULE)
        self.box(0, 0, WIDTH, HEIGHT, self.bg)
        self.text(MARGIN, 24, 'π//DECK', 12, self.fg, MONOB, tracking=.65)
        self.line(111, 24, 111, 34, self.rule)
        self.label(122, 26, 'Арт-библия', self.soft, 8.6)
        self.label(EDGE, 26, 'Атлас интерфейса   /   Android', self.soft, 8.6, 'right')
        self.line(MARGIN, 47, EDGE, 47, self.rule)
        if not cover:
            self.text(MARGIN, 62, spread.title, 35, self.fg, BOLD)
            self.para(MARGIN, 113, 805, spread.intro, 14, 19, self.soft, limit=156)

    def finish(self, spread, note):
        self.line(MARGIN, 599, EDGE, 599, self.rule)
        self.text(MARGIN, 609, note, 9.1, self.soft, MONO)
        self.text(EDGE, 608, f'{spread.number} / {len(self.spreads):02d}', 10, self.fg, MONOB, 'right')
        self.canvas.showPage()

    def picture(self, stem, coords, left, top, width, height):
        with Image.open(SHOTS / f'2026-11-{stem}.png') as original:
            picture = (original.crop(coords) if coords else original).convert('RGB')
        scale = min(width / picture.width, height / picture.height)
        draw_w, draw_h = picture.width * scale, picture.height * scale
        picture.thumbnail((int(draw_w * 4.5), int(draw_h * 4.5)), Image.Resampling.LANCZOS)
        self.canvas.drawImage(ImageReader(picture), left + (width - draw_w) / 2,
                              HEIGHT - top - (height + draw_h) / 2, draw_w, draw_h)

    def vector(self, filename, left, top, size, tint=None):
        attrs = '{http://schemas.android.com/apk/res/android}'
        root = Xml.parse(ANDROID / 'res/drawable' / (filename + '.xml')).getroot()
        side = float(root.get(attrs + 'viewportWidth'))
        group = Group()
        group.transform = (size / side, 0, 0, -size / side, 0, size)
        for node in root.findall('path'):
            fill = node.get(attrs + 'fillColor', '#00000000')
            stroke = node.get(attrs + 'strokeColor')
            shape = SvgPath(node.get(attrs + 'pathData'),
                            fillColor=None if fill == '#00000000' else HexColor(tint or ('#' + fill[-6:])),
                            strokeColor=HexColor(tint or ('#' + stroke[-6:])) if stroke else None)
            shape.strokeWidth = float(node.get(attrs + 'strokeWidth', 0))
            shape.strokeLineCap = shape.strokeLineJoin = 1
            group.add(shape)
        drawing = Drawing(size, size)
        drawing.add(group)
        renderPDF.draw(drawing, self.canvas, left, HEIGHT - top - size)

    def field(self, left, top, width, height, theme, grid=True):
        draw = self.canvas
        draw.saveState()
        path = draw.beginPath()
        path.rect(left, HEIGHT - top - height, width, height)
        draw.clipPath(path, stroke=0, fill=0)
        draw.linearGradient(left, HEIGHT - top, left + width, HEIGHT - top - height,
                            [HexColor(theme[key]) for key in ('backdropStart', 'backdropMid', 'backdropEnd')],
                            [0, .58, 1])
        if grid:
            grid_color = mix(theme['backdropMid'], theme['gridLine'], .30)
            step = 24
            for offset in range(step, int(height) + 1, step):
                self.line(left, top + offset, left + width, top + offset, grid_color, .55)
            for offset in range(-int(width), int(width * 2) + 1, step):
                self.line(left + width * .74, top, left + offset, top + height, grid_color, .55)
        draw.restoreState()

    def tab_glyph(self, index, left, top, size, color):
        if index == 0:
            self.box(left, top, size, size, color)
        elif index == 1:
            half = size / 2
            self.polygon([(left + half, top), (left + size, top + half), (left + half, top + size), (left, top + half)], color)
        else:
            for row in range(3):
                self.box(left, top + size * (.18 + row * .32), size, size * .16, color)

    def cover(self, spread):
        self.start(spread, dark=True, cover=True)
        self.label(MARGIN, 81, 'Издание ' + self.edition + '   /   ' + self.date, self.nord['accent'], 10)
        self.text(MARGIN - 3, 128, 'Арт-библия', 61, PAPER, BOLD)
        self.text(MARGIN, 209, 'π//DECK', 40, self.nord['accent'], MONOB)
        self.para(MARGIN, 288, 402, spread.intro, 16, 22.5, PAPER, limit=390)
        self.line(MARGIN, 405, 90, 405, self.nord['accent'], 2)
        self.para(MARGIN, 421, 399, spread.body('Образ'), 13.5, 19.5, PALE, limit=528)

        left, top, width, height = 480, 78, 376, 386
        self.field(left, top, width, height, self.nord)
        self.box(left, top, width, height, None, SUB)
        for mark_x in (left + 15, left + width - 15):
            for mark_y in (top + 15, top + height - 15):
                self.line(mark_x - 4, mark_y, mark_x + 4, mark_y, self.nord['muted'])
                self.line(mark_x, mark_y - 4, mark_x, mark_y + 4, self.nord['muted'])
        self.vector('ic_launcher_foreground', left + 6, top + 10, 364)
        self.label(left + 18, top + height - 36, 'Форма 01', PALE, 8)
        self.text(left + width - 17, top + height - 36, 'π / 108', 8, PALE, MONOB, 'right')
        self.label(480, 486, 'Навигация по атласу', self.nord['accent'], 8.4)
        for index, page in enumerate(self.spreads[1:]):
            row, column = index % 4, index // 4
            label_x, label_y = 480 + column * 195, 507 + row * 17
            self.text(label_x, label_y, page.number, 8.7, self.nord['accent'], MONOB)
            self.text(label_x + 22, label_y, page.title, 9.4, PAPER)
            bounds = (label_x, HEIGHT - label_y - 12, label_x + 181, HEIGHT - label_y + 2)
            self.canvas.linkRect('', 'page' + page.number, bounds, thickness=0)
        self.text(MARGIN, 562, 'ОСНОВА   /   ' + self.version, 9, PALE, MONO, tracking=.5)
        self.finish(spread, 'Локальная модель  /  Android  /  RU')

    def identity(self, spread):
        self.start(spread)
        left, top, width, height = 44, 169, 357, 282
        self.box(left, top, width, height, INK)
        for col in range(1, 10):
            self.line(left + 22 + col * 31, top + 32, left + 22 + col * 31, top + 242, '#424B5C', .55)
        for row in range(1, 7):
            self.line(left + 22, top + 25 + row * 31, left + width - 22, top + 25 + row * 31, '#424B5C', .55)
        self.vector('ic_launcher_foreground', left + 44, top + 1, 270)
        self.label(left + 14, top + 12, '01   /   Контур из приложения', PALE, 8)
        self.label(left + 14, top + height - 20, 'Сетка   108 × 108', PALE, 8)
        self.label(MARGIN, 469, 'Знак приложения')
        self.para(MARGIN, 489, width, spread.body('Знак приложения'), 12.4, 17.3, limit=582)

        right = 435
        self.label(right, 171, '02   /   Написание')
        self.text(right - 1, 195, 'π//DECK', 36, INK, MONOB)
        self.para(right, 244, EDGE - right, spread.body('Написание'), 12.5, 17, limit=307)
        self.line(right, 311, EDGE, 311, RULE)
        self.label(right, 326, '03   /   Навигация')
        labels = rows(spread.parts['Навигация'])[1:]
        for index, (_, caption, _) in enumerate(labels):
            tab_x = right + index * 137
            self.tab_glyph(index, tab_x + 34, 356, 20, INK)
            self.label(tab_x + 44, 389, caption, SUB, 8.7, 'center')
        self.line(right, 418, EDGE, 418, RULE)
        self.label(right, 432, '04   /   Действия')
        for index, icon in enumerate(('ic_copy', 'ic_share', 'ic_delete', 'ic_info')):
            self.vector(icon, right + index * 47, 457, 24, INK)
        nav_text = next(block for block in spread.parts['Навигация'].split('\n\n') if block.startswith('Три вкладки'))
        self.para(right, 498, EDGE - right, nav_text, 12.3, 17, limit=582)
        self.finish(spread, 'Первоисточники: ic_launcher_foreground.xml  /  TabBarView.java')

    def colors(self, spread):
        self.start(spread)
        for index, (theme, name) in enumerate(((self.nord, 'NORD // POLAR NIGHT'), (self.deck, 'DECK // DIMMED NEON'))):
            left = MARGIN + 414 * index
            self.box(left, 166, 398, 94, theme['background'])
            self.label(left + 15, 179, name, theme['text'], 9)
            self.box(left + 15, 200, 368, 44, theme['panel'], theme['accent'], 6)
            self.dot(left + 32, 222, 6, None, theme['accent'])
            self.dot(left + 32, 222, 2.6, theme['accent'])
            self.text(left + 46, 215, 'Модель выбрана', 14.5, theme['text'], BOLD)
            self.dot(left + 293, 222, 2.7, theme['ok'])
            self.text(left + 302, 217, 'Готово', 11.3, theme['ok'], MONO)
        for index, name in enumerate(('Поверхности и текст', 'Действие и состояние')):
            left = MARGIN + 414 * index
            self.label(left, 283, name, INK, 9.5)
            self.label(left, 304, 'Роль / назначение', SUB, 8)
            self.label(left + 176, 304, 'Nord', SUB, 8)
            self.label(left + 286, 304, 'Deck', SUB, 8)
            for row, (key, nord, deck, usage) in enumerate(rows(spread.parts[name])[1:]):
                if (self.nord[key], self.deck[key]) != (nord, deck):
                    raise ValueError(f'{key} differs between the guide and Palette.java')
                top = 322 + row * 25
                self.line(left, top - 4, left + 397, top - 4, RULE, .65)
                self.text(left, top, key, 10, INK, MONOB)
                self.text(left, top + 11, usage, 8.2, SUB, SANS)
                for column, value in enumerate((nord, deck)):
                    swatch_x = left + 176 + column * 110
                    self.box(swatch_x, top + 3, 12, 12, value, RULE, 2, .5)
                    self.text(swatch_x + 18, top + 4, value, 10.1, INK, MONO)
        self.box(MARGIN, 508, EDGE - MARGIN, 75, '#DDE4EB')
        self.box(MARGIN, 508, 4, 75, self.nord['error'])
        self.label(MARGIN + 15, 520, 'Как выбрать роль')
        self.para(MARGIN + 15, 539, 776, spread.body('Как выбрать роль'), 12.4, 17, limit=584)
        self.finish(spread, 'Цветовые роли: Palette.java  /  значения sRGB · HEX')

    def typography(self, spread):
        self.start(spread)
        right = 488
        self.label(MARGIN, 168, 'Шкала   /   при масштабе ×1,0')
        for offset, heading in [(0, 'Роль'), (170, 'Семейство'), (273, 'Кегль, sp'), (359, 'Интерлин.')]:
            self.label(MARGIN + offset, 196, heading, SUB, 8)
        for index, (role, family, size, leading) in enumerate(rows(spread.parts['Шкала'])[1:]):
            top = 217 + index * 23.8
            self.line(MARGIN, top - 5, 458, top - 5, RULE, .65)
            self.text(MARGIN, top, role, 11.6, INK)
            self.text(MARGIN + 170, top, family, 10.8, SUB, MONO if 'Mono' in family else SANS)
            self.text(MARGIN + 273, top, size, 11.1, INK, MONO)
            self.text(MARGIN + 359, top, '×' + leading, 11.1, INK, MONO)

        self.box(right, 166, EDGE - right, 143, INK)
        self.label(right + 16, 181, 'Образцы набора', self.nord['accent'], 8.3)
        self.text(right + 16, 205, 'Дека готова', 24, PAPER, BOLD)
        self.text(right + 16, 246, 'Модель работает на телефоне.', 14.5, PAPER)
        self.text(right + 16, 277, '~/.pideck/workspace', 12, self.nord['accent'], MONO)
        self.box(right, 326, 92, 48, INK, None, 5)
        self.text(right + 46, 345, 'СТОП', 12, self.nord['errorText'], MONOB, 'center')
        self.line(right + 103, 327, right + 103, 373, SUB)
        self.line(right + 99, 327, right + 107, 327, SUB)
        self.line(right + 99, 373, right + 107, 373, SUB)
        self.text(right + 117, 340, '48 dp', 13, INK, MONOB)
        self.text(right + 117, 359, 'минимум для касания', 11.5, SUB)
        self.label(right, 394, 'Геометрия')
        self.para(right, 414, EDGE - right, spread.body('Геометрия'), 12.4, 16.9, limit=502)

        self.line(MARGIN, 513, EDGE, 513, RULE)
        self.label(MARGIN, 526, 'Касание и масштаб')
        self.para(MARGIN, 546, EDGE - MARGIN, spread.body('Касание и масштаб'), 12.3, 16.1, limit=594)
        self.finish(spread, 'Образцы: системные Sans и Mono в приложении  /  параметры DeckStyle.java')

    def console(self, spread):
        self.start(spread, dark=True)
        right = 286
        self.label(MARGIN, 164, 'Снимок целиком', PALE, 8)
        self.box(MARGIN, 181, 190, 407, self.nord['panel'], self.nord['stroke'], 0)
        self.picture('console', None, MARGIN + 1, 182, 188, 405)
        anchors = [(213, '01'), (313, '02'), (492, '03')]
        for top, code in anchors:
            self.line(236, top, 245, top, self.nord['muted'], .6)
            self.text(249, top - 4, code, 8.7, self.nord['accent'], MONOB)

        details = [
            ('Показания', 164, (53, 140, 1387, 326), 182, 464, 65, 255, 310),
            ('Ответ и код', 317, (82, 927, 1358, 1134), 334, 427, 69, 411, 466),
            ('Состояние и ввод', 474, (62, 2330, 925, 2440), 489, 273, 35, 532, 593),
        ]
        for index, (title, top, crop, image_y, image_w, image_h, copy_y, end) in enumerate(details):
            self.label(right, top, f'0{index + 1}   /   {title}', self.nord['accent'], 9)
            self.picture('console', crop, right, image_y, image_w, image_h)
            self.para(right, copy_y, EDGE - right, spread.body(title), 11.8, 15.5, PAPER, limit=end)
        self.finish(spread, '2026-11-console.png   /   снимок в репозитории с 15.11.2026')

    def session_sample(self, left, top, width, height):
        theme = self.nord
        self.box(left, top, width, height, theme['background'])
        self.text(left + 12, top + 13, 'Сессии', 18, theme['text'], BOLD)
        self.label(left + width - 10, top + 20, '+ Новая', theme['accent'], 8.7, 'right')
        self.label(left + 12, top + 51, 'Сегодня', theme['muted'], 8)
        self.box(left + 12, top + 68, width - 24, 51, theme['panel'], theme['accent'], 5)
        self.text(left + 21, top + 79, 'Тесты для clamp', 11.3, theme['text'], BOLD)
        self.label(left + width - 22, top + 81, 'Сейчас', theme['ok'], 7, 'right')
        self.text(left + 21, top + 100, '4 сообщения · 0 MB · 13:08', 8.2, theme['muted'], MONO)
        self.label(left + 12, top + 135, 'Раньше', theme['muted'], 8)
        self.box(left + 12, top + 152, width - 24, 46, theme['cardFill'], theme['stroke'], 5)
        self.text(left + 21, top + 161, 'Разбор проекта', 11.3, theme['text'], BOLD)
        self.text(left + 21, top + 179, '6 сообщений · 0 MB · 24 нояб.', 8.2, theme['muted'], MONO)
        self.text(left + width - 25, top + 167, '›', 14, theme['muted'], MONO)

    def screens(self, spread):
        self.start(spread)
        panels = [('Каталог моделей', 'Фрагмент снимка', 'models', (78, 1779, 1360, 2538)),
                  ('Настройки ядра', 'Фрагмент снимка', 'settings', (78, 1297, 1360, 2013)),
                  ('Список сессий', 'Схема по интерфейсу', None, None)]
        for index, (title, kind, image, crop) in enumerate(panels):
            left = MARGIN + index * 277
            self.label(left, 169, f'0{index + 1}   /   {kind}', SUB, 8.3)
            self.text(left, 195, title, 18.5, INK, BOLD)
            self.box(left, 232, 258, 212, INK)
            if image:
                self.picture(image, crop, left + 7, 239, 244, 198)
            else:
                self.session_sample(left + 5, 234, 248, 207)
            self.para(left, 465, 254, spread.body(title), 12.1, 17, limit=592)
        self.finish(spread, 'Снимки: 2026-11-models.png  /  2026-11-settings.png  ·  схема: SessionsRootView')

    def ui_button(self, left, top, width, value, primary=True, size=9.9):
        theme = self.nord
        self.box(left, top, width, 32, theme['accent'] if primary else theme['panel'],
                 None if primary else theme['textSecondary'], 4)
        self.text(left + width / 2, top + 11, value.upper(), size,
                  theme['background'] if primary else theme['textSecondary'], MONOB, 'center')

    def states(self, spread):
        self.start(spread)
        names, roles = rows(spread.parts['Строка состояния'])
        self.box(MARGIN, 166, EDGE - MARGIN, 46, INK)
        for index, (name, role) in enumerate(zip(names, roles)):
            left = MARGIN + 16 + index * 135
            self.dot(left, 189, 3.3, self.nord[role])
            self.text(left + 10, 184, name, 11, self.nord[role], MONOB)

        left, right, top, width = MARGIN, 461, 248, 395
        theme = self.nord
        self.label(left, 229, '01   /   Схема карточки решения', SUB, 8.5)
        self.label(right, 229, '02   /   Схема карточки ошибки', SUB, 8.5)
        self.box(left, top, width, 201, theme['panel'], theme['warn'], 7, 1.3)
        self.label(left + 15, top + 15, 'Нужно ваше решение', theme['warn'], 8.8)
        self.text(left + 15, top + 42, 'Перезаписать', 16, theme['text'], BOLD)
        self.text(left + 150, top + 42, 'README.md?', 16, theme['accent'], MONOB)
        self.box(left + 15, top + 71, width - 30, 67, theme['background'], radius=4)
        self.text(left + 27, top + 86, '− Запустите приложение.', 11, theme['errorText'], MONO)
        self.text(left + 27, top + 110, '+ Откройте вкладку «Ядро».', 11, theme['ok'], MONO)
        self.ui_button(left + 15, top + 153, 178, 'Перезаписать')
        self.ui_button(left + 201, top + 153, 179, 'Не трогать', False)

        self.box(right, top, width, 201, theme['panel'], radius=7)
        self.box(right, top, 3, 201, theme['error'])
        self.label(right + 17, top + 15, 'Разрешение отозвано', theme['errorText'], 8.8)
        self.text(right + 17, top + 42, 'Termux больше не пускает', 15.7, theme['text'], BOLD)
        self.text(right + 17, top + 68, 'Android не выдал разрешение RUN_COMMAND.', 11.5, theme['textSecondary'])
        self.box(right + 17, top + 91, width - 34, 33, theme['background'], radius=4)
        self.text(right + 26, top + 102, '✓', 11.8, theme['ok'], SANS)
        self.text(right + 45, top + 102, 'Сессия и весь диалог сохранены', 11.3, theme['textSecondary'])
        self.ui_button(right + 17, top + 136, width - 34, 'Повторить настройку')
        self.text(right + width / 2, top + 179, 'Открыть настройки приложения', 9.1, theme['muted'], MONOB, 'center')

        for column_x, title in [(left, 'Запрос разрешения'), (right, 'Блокирующая ошибка')]:
            self.label(column_x, 470, title, SUB, 9)
            self.para(column_x, 492, width - 4, spread.body(title), 12.2, 17, limit=592)
        self.finish(spread, 'Схемы по DecisionCardView и FailureCardView  /  примеры текста сокращены')

    def materials(self, spread):
        self.start(spread)
        recipes = rows(spread.parts['Материал фона'])[1:]
        for index, (title, recipe, avoid) in enumerate(recipes):
            left = MARGIN + index * 277
            self.field(left, 166, 258, 127, self.nord, grid=index > 0)
            if index == 0:
                for step in range(32):
                    shade = mix(self.nord['backdropMid'], self.nord['accentAlt'], .02 + .09 * (1 - abs(16 - step) / 16))
                    self.line(left + step * 2 + 40, 292, left + step * 2 + 159, 166, shade, 2.3)
            if index == 2:
                for row in range(0, 124, 8):
                    self.box(left, 166 + row, 258, 2, '#303745')
            self.label(left + 11, 273, '0' + str(index + 1) + '   /   Фрагмент слоя', PAPER, 7.5)
            self.text(left, 309, title, 18, INK, BOLD)
            copy_end = self.para(left, 342, 254, recipe + '.', 12.2, 16.7, limit=411)
            self.para(left, copy_end + 5, 254, 'Избегать: ' + avoid[0].lower() + avoid[1:] + '.', 11.2, 15.4, SUB, limit=440)
        self.line(MARGIN, 448, EDGE, 448, RULE)
        for left, title in ((MARGIN, 'Отклик на касание'), (461, 'Долгая работа')):
            self.label(left, 462, title, SUB, 9.2)
            self.para(left, 509, 391, spread.body(title), 12.3, 16.5, limit=592)
        self.box(MARGIN, 481, 56, 16, self.nord['accent'], radius=3)
        self.line(MARGIN + 64, 489, MARGIN + 83, 489, SUB)
        self.box(MARGIN + 92, 482, 56, 16, mix(self.nord['accent'], INK, .12), radius=3)
        self.text(MARGIN + 160, 484, '100% → 88%', 10.6, SUB, MONO)
        pulse = [(461, 495), (477, 481), (493, 495), (509, 481), (525, 495), (541, 481), (609, 481)]
        for start, end in zip(pulse, pulse[1:]):
            self.line(*start, *end, SUB, 1.6)
        self.text(623, 483, 'пульсация → покой', 10.1, SUB, MONO)
        self.finish(spread, 'Схемы слоёв в увеличении  /  GridBackdropView · ScanlineView · DeckStyle')

    def release(self, spread):
        self.start(spread)
        left, right = MARGIN, 462
        self.label(left, 167, 'Пример   /   обложка анонса', SUB, 8.7)
        self.field(left, 189, 390, 246, self.nord)
        self.text(left + 15, 205, 'π//DECK', 15, self.nord['accent'], MONOB)
        self.picture('console', (82, 855, 1358, 2110), left + 165, 211, 212, 198)
        self.text(left + 15, 267, 'Код на', 23, PAPER, BOLD)
        self.text(left + 15, 297, 'телефоне', 23, PAPER, BOLD)
        self.para(left + 15, 351, 145, 'Одна функция и три теста на Python.', 11.3, 15.8, PALE)
        self.text(left + 15, 415, 'ANDROID  /  НОЯБРЬ 2026', 8.1, PALE, MONO)
        self.label(left, 457, 'Композиция обложки')
        self.para(left, 482, 386, spread.body('Композиция обложки'), 12.4, 17.2, limit=590)

        self.text(right, 166, 'Перед передачей', 20, INK, BOLD)
        cursor = 206
        for index, (title, value) in enumerate(bullets(spread.parts['Перед передачей'])):
            self.line(right, cursor - 8, EDGE, cursor - 8, RULE, .65)
            self.text(right, cursor, '0' + str(index + 1), 9.5, SUB, MONOB)
            self.text(right + 26, cursor - 1, title.rstrip('.'), 13.1, INK, BOLD)
            cursor = self.para(right + 26, cursor + 18, EDGE - right - 26, value, 11.7, 15.7, limit=594) + 16
        self.finish(spread, 'Исходные материалы и правила обновления: docs/art-bible.ru.md')


def main():
    register_fonts()
    spreads, metadata = read_guide()
    OUTPUT.parent.mkdir(exist_ok=True, parents=True)
    pending = OUTPUT.with_suffix('.tmp')
    try:
        book = Book(pending, spreads, metadata, palettes())
        renderers = (book.cover, book.identity, book.colors, book.typography, book.console,
                     book.screens, book.states, book.materials, book.release)
        for spread, render in zip(spreads, renderers, strict=True):
            render(spread)
        book.canvas.save()
        pending.replace(OUTPUT)
    finally:
        pending.unlink(missing_ok=True)
    print(f'{len(spreads)} pages: {OUTPUT.relative_to(ROOT)}')


if __name__ == '__main__':
    main()
