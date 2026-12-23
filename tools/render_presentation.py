#!/usr/bin/env python3
"""Render DIARY as a 24-second cinematic 16:9 MP4 presentation."""
import argparse, math, os, subprocess
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont, ImageFilter

W,H,FPS,DURATION=1280,720,24,24
LIME=(200,255,0); WHITE=(244,243,236); MUTED=(151,158,166)
def font(size,bold=False):
    p="/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf" if bold else "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"
    if not os.path.exists(p): p="/usr/share/fonts/truetype/liberation2/LiberationSans-Bold.ttf" if bold else "/usr/share/fonts/truetype/liberation2/LiberationSans-Regular.ttf"
    return ImageFont.truetype(p,size) if os.path.exists(p) else ImageFont.load_default()
F12,F14,F16,F18,F22,F28,F42,F52=[font(s,b) for s,b in [(12,1),(14,0),(16,1),(18,1),(22,1),(28,1),(42,1),(52,1)]]
def ease(v):
    v=max(0,min(1,v)); return 1-(1-v)**3
def rr(d,box,r,fill,outline=None,width=1): d.rounded_rectangle(tuple(int(v) for v in box),radius=int(r),fill=fill,outline=outline,width=width)
def txt(d,xy,s,f=F14,c=WHITE,anchor=None): d.text(xy,s,font=f,fill=c,anchor=anchor)
def background():
    im=Image.new("RGB",(W,H)); p=im.load()
    for y in range(H):
        t=y/H; base=(int(8+9*t),int(11+14*t),int(14+13*t))
        for x in range(W):
            g=max(0,1-math.sqrt(((x-900)/760)**2+((y-280)/620)**2))*.055
            p[x,y]=(min(255,int(base[0]+g*200)),min(255,int(base[1]+g*255)),min(255,int(base[2]+g*0)))
    dots=Image.new("RGBA",(W,H),(0,0,0,0)); dd=ImageDraw.Draw(dots)
    for x in range(28,W,34):
        for y in range(24,H,34): dd.ellipse((x,y,x+2,y+2),fill=(200,255,170,22))
    return Image.alpha_composite(im.convert("RGBA"),dots).convert("RGB")
BASE=background()
def book(d,x,y,s=.72):
    w,h=int(110*s),int(142*s)
    rr(d,(x+8,y+8,x+w+12,y+h+14),int(10*s),(0,0,0,110))
    rr(d,(x+7,y+5,x+w+8,y+h+8),int(9*s),(235,232,218))
    rr(d,(x,y,x+w,y+h),int(9*s),LIME,(226,255,145),2)
    d.rectangle((x+5,y+5,x+13,y+h-5),fill=(100,132,0))
    rr(d,(x+29*s,y+25*s,x+81*s,y+77*s),int(12*s),(178,227,0),(50,72,0),2)
    txt(d,(x+w/2,y+100*s),"DIARY",font(max(8,int(11*s)),1),(18,24,7),"mm")
    txt(d,(x+w/2,y+117*s),"STUDY SPACE",font(max(5,int(6*s)),1),(43,55,18),"mm")
def phone(d,scene,t):
    x=732+int(30*(1-ease(min(1,t/.65)))); y=42+int(math.sin(t*2.2)*3); w,h=438,628
    rr(d,(x-8,y-8,x+w+8,y+h+8),45,(0,0,0,100))
    rr(d,(x,y,x+w,y+h),42,(20,23,27),(84,92,98),2)
    rr(d,(x+10,y+10,x+w-10,y+h-10),34,(12,15,18))
    rr(d,(x+168,y+17,x+270,y+25),5,(65,70,73))
    sx,sy=x+27,y+44
    txt(d,(sx,sy),"09:41",F12,(231,234,225)); txt(d,(x+w-34,sy),"●  ▰",F12,(231,234,225),"ra")
    txt(d,(sx,sy+32),"DIARY LIFE",font(14,1)); txt(d,(sx,sy+55),"YOUR STUDY SPACE",font(7,1),MUTED)
    rr(d,(x+w-88,sy+29,x+w-31,sy+72),14,(37,43,45),(66,73,72)); txt(d,(x+w-59,sy+50),"＋",F22,LIME,"mm")
    sy+=91
    if scene in (0,1):
        rr(d,(sx,sy,x+w-27,sy+174),23,LIME)
        txt(d,(sx+22,sy+20),"СЕГОДНЯ",F12,(43,55,13)); txt(d,(sx+22,sy+53),"DIARY LIFE",F28,(15,20,7))
        txt(d,(sx+22,sy+91),"УРОВЕНЬ 01  ·  0 XP",F14,(55,67,26))
        rr(d,(sx+22,sy+130,x+w-51,sy+139),5,(168,207,0)); rr(d,(sx+22,sy+130,sx+245,sy+139),5,(34,45,0))
        txt(d,(sx+22,sy+153),"ТВОЯ НЕДЕЛЯ  ·  ТВОЙ РИТМ",F12,(47,61,9)); sy+=192
        txt(d,(sx,sy),"БЛИЖАЙШИЙ УРОК",F12,MUTED); sy+=26
        for i,(name,tm) in enumerate([("Математика","09:00"),("История","09:50"),("Английский","10:45")]):
            yy=sy+i*65; rr(d,(sx,yy,x+w-27,yy+54),14,(28,33,36),(48,55,58))
            rr(d,(sx+12,yy+14,sx+17,yy+40),3,LIME); txt(d,(sx+29,yy+13),name,F14)
            txt(d,(x+w-44,yy+26),tm,F12,MUTED,"ra")
    elif scene==2:
        txt(d,(sx,sy),"НЕДЕЛЯ",F12,LIME); txt(d,(sx,sy+31),"Расписание",F28); sy+=78
        for i,day in enumerate(["ПН","ВТ","СР","ЧТ","ПТ"]):
            bx=sx+i*75; active=i==2; rr(d,(bx,sy,bx+65,sy+78),13,LIME if active else (30,36,39))
            txt(d,(bx+32,sy+19),day,F12,(19,23,13) if active else MUTED,"mm"); txt(d,(bx+32,sy+49),str(22+i),F18,(19,23,13) if active else WHITE,"mm")
        sy+=102
        for i,(tm,name,room) in enumerate([("08:30","Алгебра","Каб. 204"),("09:25","Физика","Каб. 118"),("10:20","Литература","Каб. 306"),("11:15","История","Каб. 210"),("12:10","Английский","Каб. 112")]):
            yy=sy+i*78; rr(d,(sx,yy,x+w-27,yy+66),14,(28,33,36),(48,55,58))
            txt(d,(sx+14,yy+13),tm,F12,LIME); txt(d,(sx+86,yy+12),name,F14); txt(d,(sx+86,yy+36),room,F12,MUTED)
    elif scene==3:
        txt(d,(sx,sy),"ПЛАНИРОВЩИК",F12,LIME); txt(d,(sx,sy+31),"Домашняя работа",F28); sy+=88
        rr(d,(sx,sy,x+w-27,sy+88),18,(37,43,43)); txt(d,(sx+17,sy+15),"ПРОГРЕСС НЕДЕЛИ",F12,MUTED); txt(d,(sx+17,sy+43),"7 из 10 заданий",F18)
        rr(d,(sx+245,sy+34,x+w-45,sy+48),7,(65,72,67)); rr(d,(sx+245,sy+34,sx+330,sy+48),7,LIME); sy+=106
        for i,(name,desc,done) in enumerate([("Математика","№ 245, 248 · до завтра",1),("Физика","Задачи по теме · сегодня",1),("История","Параграф 18 · завтра",0),("Английский","Workbook p. 42 · пятница",0),("География","Контурная карта · пятница",0)]):
            yy=sy+i*76; rr(d,(sx,yy,x+w-27,yy+64),14,(28,33,36),(48,55,58))
            rr(d,(sx+13,yy+17,sx+36,yy+40),7,LIME if done else (45,52,55),LIME if done else (90,99,98),2)
            if done: d.line((sx+19,yy+28,sx+24,yy+33,sx+32,yy+22),fill=(16,23,5),width=2)
            txt(d,(sx+49,yy+12),name,F14); txt(d,(sx+49,yy+35),desc,font(10),MUTED)
    elif scene==4:
        txt(d,(sx,sy),"АНАЛИТИКА",F12,LIME); txt(d,(sx,sy+31),"Мои оценки",F28); sy+=90
        rr(d,(sx,sy,x+w-27,sy+160),20,LIME); txt(d,(sx+20,sy+17),"СРЕДНИЙ БАЛЛ",F12,(53,66,21))
        txt(d,(sx+20,sy+47),"4.72",F52,(13,19,5)); txt(d,(sx+20,sy+112),"Цель: 4.80  ·  почти там",F12,(49,62,18)); sy+=183
        txt(d,(sx,sy),"ДИНАМИКА ЗА МЕСЯЦ",F12,MUTED); sy+=30
        vals=[.42,.58,.49,.64,.60,.78,.72,.90,.83,1,.95]; base=sy+150
        for i,v in enumerate(vals):
            bx=sx+i*34; hh=int(v*118); rr(d,(bx,base-hh,bx+19,base),8,LIME if i>=8 else (67,82,74))
        d.line((sx,base+1,x+w-27,base+1),fill=(66,75,73),width=1); sy=base+27
        for i,(name,grade) in enumerate([("Математика","5.0"),("Английский","4.8"),("Физика","4.6")]):
            txt(d,(sx,sy+i*38),name,F12); txt(d,(x+w-35,sy+i*38),grade,F12,LIME,"ra")
    else:
        txt(d,(sx,sy),"ТВОЁ ПРОСТРАНСТВО",F12,LIME); txt(d,(sx,sy+31),"Учись по-своему",F28); sy+=89
        items=[("ПЛАНИРОВЩИК","Планы и задачи"),("ЗАМЕТКИ","Все мысли рядом"),("КАЛЕНДАРЬ","Важные даты"),("ПРИВЫЧКИ","Твой прогресс"),("КАРТОЧКИ","Повторение тем"),("AI-ПОМОЩНИК","Разбор заданий")]
        for i,(title,desc) in enumerate(items):
            col=i%2; row=i//2; bx=sx+col*188; by=sy+row*133
            rr(d,(bx,by,bx+174,by+117),18,(28,34,36),(50,58,58)); rr(d,(bx+13,by+13,bx+49,by+49),12,(52,68,34))
            txt(d,(bx+31,by+31),["↗","✎","▦","✓","▤","✦"][i],F18,LIME,"mm")
            txt(d,(bx+13,by+65),title,F12); txt(d,(bx+13,by+87),desc,font(10),MUTED)
    rr(d,(x+36,y+h-53,x+w-36,y+h-26),14,(31,37,39))
    for i,ic in enumerate(["⌂","▦","✓","↗","☷"]):
        txt(d,(x+75+i*72,y+h-39),ic,F16,LIME if i==scene%5 else (153,161,158),"mm")

SCENES=[
("STUDY SPACE  /  2.04","ТВОЯ УЧЁБА.","ТВОЙ РИТМ.","Живой учебный интерфейс с прогрессом и личными рекордами.",0),
("01  /  МОЙ ДЕНЬ","Начни день","с ясным планом.","Уроки, задачи и прогресс собраны на одном экране.",1),
("02  /  ПЛАНИРОВАНИЕ","Неделя","под контролем.","Быстрый взгляд на уроки, время и кабинеты.",2),
("03  /  ЗАДАНИЯ","Меньше хаоса.","Больше сделанного.","Отмечай готовое и держи дедлайны на виду.",3),
("04  /  АНАЛИТИКА","Видишь прогресс.","Понимаешь цель.","Средний балл и динамика по предметам в одном месте.",4),
("05  /  ИНСТРУМЕНТЫ","Твоё учебное","пространство.","Заметки, календарь, привычки, карточки и AI-помощник.",5),
("DIARY LIFE 2.04","Учёба в твоём","ритме.","DIARY LIFE. STUDY SPACE. Всё важное рядом.",5),
]
def frame_at(ts,idx):
    dur=DURATION/len(SCENES); p=(ts-idx*dur)/dur
    alpha=min(1,ease(p/.22),ease((1-p)/.12))
    layer=Image.new("RGBA",(W,H),(0,0,0,0)); d=ImageDraw.Draw(layer)
    d.ellipse((665,80,1250,665),outline=(200,255,0,30),width=1); d.ellipse((720,130,1194,604),outline=(200,255,0,18),width=1)
    kicker,a,b,sub,sc=SCENES[idx]; slide=int((1-ease(min(1,p/.28)))*36)
    txt(d,(90,115),kicker,F12,LIME); txt(d,(90,205+slide),a,F52); txt(d,(90,272+slide),b,F52,LIME)
    words=sub.split(); lines=[]; cur=""
    for word in words:
        trial=(cur+" "+word).strip()
        if d.textbbox((0,0),trial,font=F18)[2]>510 and cur: lines.append(cur); cur=word
        else: cur=trial
    if cur: lines.append(cur)
    for i,line in enumerate(lines[:3]): txt(d,(92,382+slide+i*31),line,F18,MUTED)
    book(d,94,520,.72); txt(d,(190,540),"DIARY",F18); txt(d,(190,565),"STUDY SPACE",font(10,1),MUTED)
    rr(d,(90,638,570,642),2,(60,68,66,180)); rr(d,(90,638,90+int(480*((idx+p)/len(SCENES))),642),2,(200,255,0,245))
    phone(d,sc,p)
    if idx==6:
        rr(d,(752,550,1135,612),20,(200,255,0,245)); txt(d,(943,581),"STUDY SPACE  ·  DIARY",F16,(15,20,7),"mm")
    if alpha<1: layer.putalpha(layer.getchannel("A").point(lambda v:int(v*alpha)))
    out=Image.alpha_composite(BASE.convert("RGBA"),layer)
    od=ImageDraw.Draw(out); rr(od,(0,H-4,W,H),0,(36,43,43,255)); rr(od,(0,H-4,int(W*ts/DURATION),H),0,(200,255,0,255))
    return out.convert("RGB")
def main():
    ap=argparse.ArgumentParser(); ap.add_argument("--output",default="dist/DIARY-2.04-presentation.mp4"); args=ap.parse_args()
    out=Path(args.output); out.parent.mkdir(parents=True,exist_ok=True)
    cmd=["ffmpeg","-y","-loglevel","error","-f","rawvideo","-pix_fmt","rgb24","-s",f"{W}x{H}","-r",str(FPS),"-i","-","-an","-c:v","libx264","-preset","medium","-crf","20","-pix_fmt","yuv420p","-movflags","+faststart",str(out)]
    proc=subprocess.Popen(cmd,stdin=subprocess.PIPE)
    try:
        for i in range(FPS*DURATION):
            t=i/FPS; idx=min(len(SCENES)-1,int(t/(DURATION/len(SCENES))))
            proc.stdin.write(frame_at(t,idx).tobytes())
        proc.stdin.close(); code=proc.wait()
        if code: raise SystemExit("ffmpeg failed: "+str(code))
    except BrokenPipeError:
        proc.wait(); raise SystemExit("ffmpeg stopped unexpectedly")
    print(f"Rendered {out}: {DURATION}s, {W}x{H}, {FPS}fps")
if __name__=="__main__": main()
