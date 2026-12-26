"""Build the static, credential-free QR locally. Browsers never call an external QR service."""
from pathlib import Path
from reportlab.graphics.barcode.qrencoder import QRCode, QRErrorCorrectLevel

web = Path(__file__).resolve().parents[1] / 'web'
url = 'https://ehms.bproject.de5.net/ehm/mobile.html?page=alarm-center'
qr = QRCode(None, QRErrorCorrectLevel.M)
qr.addData(url)
qr.make()
side = qr.getModuleCount()
size = side + 8

segments = []
for y, line in enumerate(qr.modules):
    x = 0
    while x < side:
        if not line[x]:
            x += 1
            continue
        end = x + 1
        while end < side and line[end]:
            end += 1
        run = end - x
        segments.append(f'M{x+4} {y+4}h{run}v1h-{run}z')
        x = end
svg = (
    f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {size} {size}" shape-rendering="crispEdges">\n'
    f'  <title>EHMS phone workbench</title>\n'
    f'  <desc>{url}</desc>\n'
    f'  <rect width="{size}" height="{size}" fill="#fff"/>\n'
    f'  <path d="{"".join(segments)}" fill="#000"/>\n</svg>\n'
)
(web / 'mobile-workbench-qr.svg').write_text(svg, encoding='utf-8', newline='\n')
print(f'{side} QR modules with a four-module quiet zone; correction M')
