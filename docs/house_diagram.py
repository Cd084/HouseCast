"""Generates docs/house-light.svg and docs/house-dark.svg (the README diagram). Run: python docs/house_diagram.py"""
from pathlib import Path

OUT = Path(__file__).parent

THEMES = {
    "light": dict(bg="#ffffff", wall="#3b3a36", room="#faf8f3", room2="#f3efe6", ground="#e9e1d1", text="#1d1d1b",
                  muted="#6b6b66", dev="#ffffff", devs="#3b3a36", accent="#c9682b", bt="#2f6fde", wire="#3b3a36",
                  roof="#efe7da", sky="#ffffff", tree="#7fa66b", trunk="#8a6a4a", server="#2d2d2a", servert="#f4f4f1", spotify="#1db954"),
    "dark": dict(bg="#0d1117", wall="#c9c9c2", room="#171a1f", room2="#1c2026", ground="#2a251d", text="#ecece8",
                 muted="#9a9a93", dev="#22262c", devs="#c9c9c2", accent="#e08a4f", bt="#6b9cff", wire="#c9c9c2",
                 roof="#1f232a", sky="#0d1117", tree="#5f8a4f", trunk="#7a5d40", server="#e6e6e0", servert="#16181c", spotify="#1ed760"),
}

W, H = 1200, 760


def svg(t):
    o = []
    a = o.append

    def text(x, y, s, size=14, weight=400, fill=None, anchor="start", italic=False):
        st = ' font-style="italic"' if italic else ""
        a(f'<text x="{x}" y="{y}" font-size="{size}" font-weight="{weight}" fill="{fill or t["text"]}" '
          f'text-anchor="{anchor}"{st}>{s}</text>')

    def wifi(x, y, s=1.0, color=None):
        c = color or t["accent"]
        a(f'<g fill="none" stroke="{c}" stroke-width="{2.2*s:.1f}" stroke-linecap="round">'
          f'<path d="M{x-11*s:.1f} {y-7*s:.1f} a{15.5*s:.1f} {15.5*s:.1f} 0 0 1 {22*s:.1f} 0"/>'
          f'<path d="M{x-6.5*s:.1f} {y-2.5*s:.1f} a{9*s:.1f} {9*s:.1f} 0 0 1 {13*s:.1f} 0"/></g>'
          f'<circle cx="{x}" cy="{y+1.5*s:.1f}" r="{2*s:.1f}" fill="{c}"/>')

    def phone(x, yb, label=True):
        """HouseCast node phone, bottom at yb, centred on x."""
        w, h = 18, 32
        a(f'<rect x="{x-w/2}" y="{yb-h}" width="{w}" height="{h}" rx="3.5" fill="{t["dev"]}" stroke="{t["devs"]}" stroke-width="1.6"/>')
        a(f'<rect x="{x-w/2+3}" y="{yb-h+4}" width="{w-6}" height="{h-10}" rx="1" fill="{t["accent"]}" opacity=".85"/>')
        wifi(x, yb - h - 10, 0.7)
        if label:
            text(x, yb + 15, "node", 11, fill=t["muted"], anchor="middle")

    def speaker(x, yb, h=44):
        w = 26
        a(f'<rect x="{x-w/2}" y="{yb-h}" width="{w}" height="{h}" rx="3" fill="{t["dev"]}" stroke="{t["devs"]}" stroke-width="1.6"/>')
        a(f'<circle cx="{x}" cy="{yb-h+11}" r="4.5" fill="none" stroke="{t["devs"]}" stroke-width="1.4"/>')
        a(f'<circle cx="{x}" cy="{yb-13}" r="8" fill="none" stroke="{t["devs"]}" stroke-width="1.4"/>')

    def amp(x, yb, w=74, label="amp"):
        h = 26
        a(f'<rect x="{x-w/2}" y="{yb-h}" width="{w}" height="{h}" rx="3" fill="{t["dev"]}" stroke="{t["devs"]}" stroke-width="1.6"/>')
        a(f'<rect x="{x-w/2+7}" y="{yb-h+8}" width="{w*0.38:.0f}" height="9" rx="1.5" fill="{t["muted"]}" opacity=".45"/>')
        for k in (0.68, 0.84):
            a(f'<circle cx="{x-w/2+w*k:.1f}" cy="{yb-h/2}" r="5" fill="none" stroke="{t["devs"]}" stroke-width="1.4"/>')
        text(x, yb + 15, label, 11, fill=t["muted"], anchor="middle")

    def bt_glyph(x, y, s=1.0):
        c = t["bt"]
        a(f'<circle cx="{x}" cy="{y}" r="{9*s}" fill="{c}"/>'
          f'<path d="M{x-3.2*s:.1f} {y-3*s:.1f} L{x+3.2*s:.1f} {y+3*s:.1f} L{x} {y+6*s:.1f} V{y-6*s:.1f} '
          f'L{x+3.2*s:.1f} {y-3*s:.1f} L{x-3.2*s:.1f} {y+3*s:.1f}" fill="none" stroke="#fff" stroke-width="{1.5*s:.1f}" '
          f'stroke-linejoin="round" stroke-linecap="round"/>')

    def bt_speaker(x, yb, w=62, h=30, label="Bluetooth speaker", handle=False):
        if handle:
            a(f'<path d="M{x-w/2+8} {yb-h} v-10 h{w-16} v10" fill="none" stroke="{t["devs"]}" stroke-width="3" stroke-linejoin="round"/>')
        a(f'<rect x="{x-w/2}" y="{yb-h}" width="{w}" height="{h}" rx="9" fill="{t["dev"]}" stroke="{t["devs"]}" stroke-width="1.6"/>')
        for i in range(5):
            for j in range(2):
                a(f'<circle cx="{x-w/2+13+i*(w-26)/4:.1f}" cy="{yb-h+10+j*10}" r="1.6" fill="{t["devs"]}"/>')
        text(x, yb + 15, label, 11, fill=t["muted"], anchor="middle")

    def cable(x1, y1, x2, y2):
        a(f'<path d="M{x1} {y1} C{x1} {y1+14}, {x2} {y2+14}, {x2} {y2}" fill="none" stroke="{t["wire"]}" stroke-width="2.2" stroke-linecap="round"/>')

    def bt_link(x1, y1, x2, y2):
        mx, my = (x1 + x2) / 2, min(y1, y2) - 18
        a(f'<path d="M{x1} {y1} Q{mx} {my-10} {x2} {y2}" fill="none" stroke="{t["bt"]}" stroke-width="2.2" stroke-dasharray="5 4" stroke-linecap="round"/>')
        bt_glyph(mx, my - 4, 0.85)

    def room(x, y, w, h, name, sub=None, fill=None):
        a(f'<rect x="{x}" y="{y}" width="{w}" height="{h}" fill="{fill or t["room"]}"/>')
        text(x + 14, y + 24, name, 15, 600)
        if sub:
            text(x + 14, y + 41, sub, 12, fill=t["muted"])

    a(f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {W} {H}" width="{W}" height="{H}" '
      f'font-family="-apple-system, BlinkMacSystemFont, \'Segoe UI\', Helvetica, Arial, sans-serif">')
    a(f'<rect width="{W}" height="{H}" fill="{t["bg"]}"/>')

    # ground (everything below y=470 outside the house is soil)
    GY = 470
    a(f'<rect x="0" y="{GY}" width="{W}" height="{H-GY-90}" fill="{t["ground"]}"/>')
    a(f'<line x1="0" y1="{GY}" x2="{W}" y2="{GY}" stroke="{t["wall"]}" stroke-width="2"/>')

    # ---- house: x 250..850; floors 150-310, 310-470, basement 470-640
    X0, X1 = 250, 850
    a(f'<polygon points="{X0-24},150 550,46 {X1+24},150" fill="{t["roof"]}" stroke="{t["wall"]}" stroke-width="3" stroke-linejoin="round"/>')
    room(X0, 150, 300, 160, "Bedroom", "phone → Bluetooth speaker")
    room(550, 150, 300, 160, "Office", "phone → powered speakers")
    room(X0, 310, 300, 160, "Kitchen", "phone → amp + speakers")
    room(550, 310, 300, 160, "Living room", "phone → AV receiver")
    room(X0, 470, 300, 170, "Server closet", None, t["room2"])
    room(550, 470, 300, 170, "Rec room", "phone → amp + speakers", t["room2"])
    a(f'<rect x="{X0}" y="150" width="{X1-X0}" height="490" fill="none" stroke="{t["wall"]}" stroke-width="3"/>')
    for y in (310, 470):
        a(f'<line x1="{X0}" y1="{y}" x2="{X1}" y2="{y}" stroke="{t["wall"]}" stroke-width="3"/>')
    a(f'<line x1="550" y1="150" x2="550" y2="640" stroke="{t["wall"]}" stroke-width="2"/>')

    # Bedroom: phone -> BT speaker
    phone(320, 290); bt_speaker(450, 290); bt_link(332, 262, 440, 260)
    # Office: phone -> powered speakers (wired)
    phone(610, 290); speaker(720, 290, 40); speaker(800, 290, 40); cable(619, 278, 707, 270)
    text(760, 305, "powered speakers", 11, fill=t["muted"], anchor="middle")
    # Kitchen: phone -> amp + speakers
    phone(300, 450); amp(400, 450); speaker(470, 450, 40); speaker(510, 450, 40); cable(309, 438, 363, 437)
    # Living room: phone -> AV receiver + speakers
    phone(600, 450); amp(690, 450, 84, "AV receiver"); speaker(775, 450, 56); speaker(820, 450, 56); cable(609, 438, 648, 437)
    # Rec room: phone -> amp + speakers
    phone(600, 620); amp(700, 620); speaker(775, 620, 46); speaker(815, 620, 46); cable(609, 608, 663, 607)

    # Server closet: Plex server + HouseCast server (Docker)
    def server(x, y, w, h, title, sub):
        a(f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="6" fill="{t["server"]}"/>')
        for i in range(3):
            a(f'<rect x="{x+10}" y="{y+10+i*9}" width="{w-20}" height="5" rx="2" fill="{t["servert"]}" opacity=".22"/>')
            a(f'<circle cx="{x+w-16}" cy="{y+12.5+i*9}" r="1.8" fill="{t["accent"]}"/>')
        text(x + w / 2, y + h - 22, title, 13, 700, t["servert"], "middle")
        text(x + w / 2, y + h - 8, sub, 10.5, 400, t["servert"], "middle")

    server(268, 530, 118, 84, "HouseCast", "server (Docker)")
    server(414, 530, 118, 84, "Plex Media", "Server")
    # music flows Plex -> HouseCast
    a(f'<defs><marker id="ar" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">'
      f'<path d="M0 0 L10 5 L0 10 z" fill="{t["text"]}"/></marker>'
      f'<marker id="arA" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">'
      f'<path d="M0 0 L10 5 L0 10 z" fill="{t["accent"]}"/></marker></defs>')
    a(f'<line x1="412" y1="572" x2="390" y2="572" stroke="{t["text"]}" stroke-width="2" marker-end="url(#ar)"/>')
    text(400, 630, "music", 11, fill=t["muted"], anchor="middle")
    # HouseCast broadcasts to every node over Wi-Fi
    wifi(327, 517, 1.0)
    text(400, 505, "one synced stream", 12, 600, t["accent"], "start")
    text(400, 519, "to every node, over Wi-Fi", 12, 400, t["accent"], "start")

    # ---- garage (attached, right)
    GX0, GX1 = 850, 1035
    a(f'<polygon points="{GX0},340 {(GX0+GX1)/2},300 {GX1+12},340" fill="{t["roof"]}" stroke="{t["wall"]}" stroke-width="3" stroke-linejoin="round"/>')
    a(f'<rect x="{GX0}" y="340" width="{GX1-GX0}" height="{GY-340}" fill="{t["room"]}" stroke="{t["wall"]}" stroke-width="3"/>')
    text(GX0 + 14, 364, "Garage", 15, 600)
    text(GX0 + 14, 381, "phone → jobsite radio", 12, fill=t["muted"])
    phone(885, 450); bt_speaker(985, 450, 70, 32, "Bluetooth radio", handle=True); bt_link(897, 432, 966, 424)

    # ---- backyard
    a(f'<rect x="1068" y="{GY-120}" width="12" height="120" fill="{t["trunk"]}" opacity=".0"/>')
    a(f'<rect x="1142" y="{GY-70}" width="9" height="70" fill="{t["trunk"]}"/>')
    a(f'<circle cx="1146" cy="{GY-92}" r="38" fill="{t["tree"]}"/>')
    text(1056, 300, "Backyard", 15, 600)
    text(1056, 317, "phone → Bluetooth", 12, fill=t["muted"])
    text(1056, 332, "speaker", 12, fill=t["muted"])
    phone(1066, GY - 20, label=False)
    text(1066, GY - 6 + 0, "", 1)
    bt_speaker(1118, GY - 4, 46, 26, "", False)
    bt_link(1076, GY - 48, 1110, GY - 32)

    # ---- casting from anywhere (left)
    text(24, 176, "Cast from anywhere", 16, 700)
    text(24, 195, "anyone in your Plex Home,", 12, fill=t["muted"])
    text(24, 210, "or any Spotify app", 12, fill=t["muted"])
    # Plexamp on a phone
    a(f'<rect x="58" y="232" width="34" height="58" rx="6" fill="{t["dev"]}" stroke="{t["devs"]}" stroke-width="1.8"/>')
    a(f'<rect x="63" y="240" width="24" height="36" rx="2" fill="{t["text"]}" opacity=".85"/>')
    a(f'<path d="M70 251 l10 6 l-10 6z" fill="{t["bg"]}"/>')
    text(104, 257, "Plexamp", 14, 600)
    text(104, 273, "or Plex", 12, fill=t["muted"])
    # DukeBoxarr on a tablet
    a(f'<rect x="40" y="310" width="88" height="58" rx="7" fill="{t["dev"]}" stroke="{t["devs"]}" stroke-width="1.8"/>')
    a(f'<rect x="47" y="317" width="74" height="44" rx="2" fill="{t["text"]}" opacity=".85"/>')
    for i in range(3):
        a(f'<rect x="{52+i*23}" y="322" width="19" height="34" rx="1.5" fill="{t["bg"]}" opacity=".85"/>')
    text(140, 335, "DukeBoxarr", 14, 600)
    text(140, 351, "jukebox", 12, fill=t["muted"])
    # Spotify on a laptop (Spotify Connect)
    a(f'<rect x="46" y="388" width="76" height="48" rx="4" fill="{t["dev"]}" stroke="{t["devs"]}" stroke-width="1.8"/>')
    a(f'<rect x="52" y="394" width="64" height="36" rx="1.5" fill="{t["text"]}" opacity=".85"/>')
    a(f'<circle cx="84" cy="412" r="11" fill="{t["spotify"]}"/>')
    a(f'<path d="M80.5 406.5 l9 5.5 l-9 5.5z" fill="{t["bg"]}"/>')
    a(f'<path d="M36 438 h96 l-7 7 h-82 z" fill="{t["dev"]}" stroke="{t["devs"]}" stroke-width="1.8" stroke-linejoin="round"/>')
    text(140, 409, "Spotify", 14, 600)
    text(140, 425, "Premium", 12, fill=t["muted"])
    # cast arrows -> HouseCast server: each runs right from its device, then
    # down a channel beside the house (nested, so they never cross)
    def cast_arrow(x0, y0, xc, y1):
        r = 10
        a(f'<path d="M{x0} {y0} H{xc-r} Q{xc} {y0} {xc} {y0+r} V{y1-r} Q{xc} {y1} {xc+r} {y1} H264" fill="none" '
          f'stroke="{t["accent"]}" stroke-width="2.4" stroke-linejoin="round" marker-end="url(#arA)"/>')

    cast_arrow(172, 262, 238, 550)
    cast_arrow(222, 342, 228, 566)
    cast_arrow(200, 418, 218, 582)
    text(206, 506, "cast to “HouseCast”", 12, 600, t["accent"], "end")
    text(206, 521, "last cast wins", 11, 400, t["muted"], "end")

    # ---- legend
    LY = H - 52
    lx = 40
    a(f'<line x1="{lx}" y1="{LY}" x2="{lx+40}" y2="{LY}" stroke="{t["wire"]}" stroke-width="2.4" stroke-linecap="round"/>')
    text(lx + 50, LY + 5, "audio cable (headphone jack / USB)", 13)
    lx = 350
    a(f'<line x1="{lx}" y1="{LY}" x2="{lx+40}" y2="{LY}" stroke="{t["bt"]}" stroke-width="2.4" stroke-dasharray="5 4" stroke-linecap="round"/>')
    bt_glyph(lx + 20, LY, 0.7)
    text(lx + 50, LY + 5, "Bluetooth", 13)
    lx = 490
    wifi(lx + 12, LY + 2, 0.8)
    text(lx + 32, LY + 5, "synced audio over Wi-Fi (Snapcast)", 13)
    lx = 790
    a(f'<rect x="{lx}" y="{LY-16}" width="18" height="30" rx="3.5" fill="{t["dev"]}" stroke="{t["devs"]}" stroke-width="1.6"/>'
      f'<rect x="{lx+3}" y="{LY-12}" width="12" height="20" rx="1" fill="{t["accent"]}" opacity=".85"/>')
    text(lx + 28, LY + 5, "HouseCast node: an old Android phone", 13)
    text(40, LY + 32, "Each room's delay offset lines up cable and Bluetooth outputs, so every room plays the same moment of the song.", 12,
         fill=t["muted"])
    a("</svg>")
    return "\n".join(o)


for name, th in THEMES.items():
    (OUT / f"house-{name}.svg").write_text(svg(th), encoding="utf-8")
print("ok")
