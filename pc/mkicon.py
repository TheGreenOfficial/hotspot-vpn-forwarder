from PIL import Image, ImageDraw
S=1024
im=Image.new("RGBA",(S,S),(0,0,0,0)); d=ImageDraw.Draw(im)
d.rounded_rectangle((0,0,S-1,S-1),radius=230,fill=(15,23,42,255))
# shield with vertical green gradient
sh=[(512,130),(840,255),(840,520),(700,740),(512,880),(324,740),(184,520),(184,255)]
mask=Image.new("L",(S,S),0); ImageDraw.Draw(mask).polygon(sh,fill=255)
g=Image.new("RGBA",(S,S))
gd=ImageDraw.Draw(g)
for y in range(S):
    t=min(max((y-130)/750,0),1)
    gd.line((0,y,S,y),fill=(int(52-30*t),int(230-50*t),int(190-40*t),255))
im.paste(g,(0,0),mask)
# wifi arcs + dot in dark navy
c=(15,23,42,255); cx,cy=512,610
for r,w in ((300,52),(205,52),(110,52)):
    d.arc((cx-r,cy-r,cx+r,cy+r),start=225,end=315,fill=c,width=w)
d.ellipse((cx-42,cy-42,cx+42,cy+42),fill=c)
im.save("icon.ico",sizes=[(16,16),(24,24),(32,32),(48,48),(64,64),(128,128),(256,256)])
im.resize((256,256),Image.LANCZOS).save("icon_preview.png")
