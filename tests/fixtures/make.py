"""Tiny original fixtures for offline and resource-constrained software-emulator QA."""
from PIL import Image, ImageDraw
from pathlib import Path
p=Path(__file__).resolve().parent
im=Image.new('RGB',(71,53),(232,36,18));d=ImageDraw.Draw(im);d.rectangle((40,0,70,26),fill=(11,33,235));d.rectangle((0,27,39,52),fill=(12,200,35));d.rectangle((40,27,70,52),fill=(244,235,60));d.line((1,49,68,3),fill=(235,235,232),width=2)
im.save(p/'esr-color.png'); exif=im.getexif();exif[274]=6
im.save(p/'esr-exif6.jpg',quality=96,exif=exif)
im=Image.new('RGBA',(79,59));d=ImageDraw.Draw(im);d.ellipse((15,5,65,53),fill=(20,125,224,126));d.rectangle((28,16,48,41),fill=(235,40,23,255));d.line((6,51,69,5),fill=(10,244,214,180),width=3);im.save(p/'esr-alpha.png')
im=Image.new('RGB',(277,193),(103,126,157));d=ImageDraw.Draw(im)
for x in range(277):
 v=(111+x%130,111+x%113,120+x%112)
 d.line((x,0,x,192),fill=v)
d.line((3,3,274,190),fill=(15,26,38),width=3);d.ellipse((52,25,196,168),outline=(240,90,20),width=4);im.save(p/'esr-tile.png')
(p/'esr-bad.png').write_bytes(b'\x89PNG\r\n\x1a\nINCOMPLETE-IMAGE')
# 16 MP input at 4x needs > 1 GiB of guarded pixel memory. Uniform color keeps
# the compressed fixture tiny; a correct implementation refuses at its header.
Image.new("RGB", (4000, 4000), (20, 130, 60)).save(p/"esr-large.png", optimize=True)
# Minimal single tile, with both dimensions below the ten-pixel reflection halo.
im=Image.new("RGB", (9, 7), (165, 25, 22));d=ImageDraw.Draw(im);d.rectangle((5,2,8,6),fill=(17,38,220));im.save(p/"esr-min.png")
