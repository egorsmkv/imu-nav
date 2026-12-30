#!/usr/bin/env python3
"""Regenerate the project-site icons and social preview images in site/assets (needs Pillow and DejaVu fonts)."""
from PIL import Image, ImageDraw, ImageFont, ImageFilter
import sys
from pathlib import Path
R=str(Path(__file__).resolve().parent.parent)+'/'
NAVY=(7,19,34,255)
fg=Image.open(R+'app/src/main/res/drawable-nodpi/ic_launcher_foreground.png').convert('RGBA')
def icon(size):
    im=Image.new('RGBA',(size,size),(0,0,0,0))
    m=Image.new('L',(size,size),0); ImageDraw.Draw(m).rounded_rectangle([0,0,size-1,size-1],radius=size*0.22,fill=255)
    bg=Image.new('RGBA',(size,size),NAVY); im.paste(bg,(0,0),m)
    # adaptive icon foreground: 108dp canvas, visible 72dp -> crop centre 2/3
    c=fg.crop((72,72,360,360)).resize((size,size),Image.LANCZOS)
    im.alpha_composite(c); return im
icon(192).save(R+'site/assets/icon-192.png',optimize=True)
icon(64).save(R+'site/assets/favicon.png',optimize=True)
def font(bold,sz):
    for p in ['/usr/share/fonts/truetype/dejavu/DejaVuSans%s.ttf'%('-Bold' if bold else '')]:
        return ImageFont.truetype(p,sz)
def og(lang,title,sub):
    W,H=1200,630
    im=Image.new('RGBA',(W,H),NAVY)
    glow=Image.new('RGBA',(W,H),(0,0,0,0)); ImageDraw.Draw(glow).ellipse([700,-250,1400,450],fill=(30,190,242,70))
    im.alpha_composite(glow.filter(ImageFilter.GaussianBlur(120)))
    grid=Image.new('RGBA',(W,H),(0,0,0,0)); g=ImageDraw.Draw(grid)
    for x in range(0,W,48): g.line([(x,0),(x,H)],fill=(255,255,255,12))
    for y in range(0,H,48): g.line([(0,y),(W,y)],fill=(255,255,255,12))
    im.alpha_composite(grid); d=ImageDraw.Draw(im)
    im.alpha_composite(icon(88),(70,70))
    d.text((176,92),'IMU Nav',font=font(True,44),fill='white')
    y=210
    for line in title:
        d.text((70,y),line,font=font(True,62),fill=(255,255,255)); y+=76
    y+=14
    for line in sub:
        d.text((70,y),line,font=font(False,25),fill=(190,205,222)); y+=36
    # Telegram pill: paper-plane glyph and the group handle
    f=font(True,26); label='t.me/imu_nav'
    tw=d.textlength(label,font=f); px,py=70,H-112; ph=52
    d.rounded_rectangle([px,py,px+ph+tw+28,py+ph],radius=ph//2,fill=(30,190,242,255))
    cx,cy=px+30,py+ph//2
    d.polygon([(cx-13,cy-1),(cx+13,cy-11),(cx+7,cy+12),(cx+1,cy+4)],fill=(7,19,34,255))
    d.text((px+ph+6,cy),label,font=f,fill=(7,19,34),anchor='lm')
    shot=Image.open(R+'docs/images/navigation-without-gps.webp').convert('RGBA')
    w=300; h=int(w*shot.height/shot.width); shot=shot.resize((w,h),Image.LANCZOS)
    m=Image.new('L',(w,h),0); ImageDraw.Draw(m).rounded_rectangle([0,0,w-1,h-1],radius=26,fill=255)
    frame=Image.new('RGBA',(w+18,h+18),(0,0,0,0)); ImageDraw.Draw(frame).rounded_rectangle([0,0,w+17,h+17],radius=34,fill=(11,15,22,255))
    frame.paste(shot,(9,9),m)
    im.alpha_composite(frame,(840,90))
    im.convert('RGB').save(R+'site/assets/og-%s.png'%lang,optimize=True)
og('en',['Keeps navigating','when GPS lies.'],['Offline Android navigator that detects jammed','or spoofed GPS and follows your route with','motion sensors, cell towers and maps.'])
og('uk',['Веде далі,','коли GPS бреше.'],['Офлайн-навігатор для Android, що розпізнає','глушіння й підміну GPS і веде маршрутом','за датчиками руху, вишками й картою.'])
