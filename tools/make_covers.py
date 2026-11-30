#!/usr/bin/env python3
# 生成 mytvbox 小红书图文（1080x1440）
import os, subprocess, base64
from string import Template

OUT = os.path.expanduser("~/Projects/android-tvbox/dist/covers")
os.makedirs(OUT, exist_ok=True)
ICON = os.path.expanduser("~/Projects/android-tvbox/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png")
icon_b64 = ""
if os.path.exists(ICON):
    icon_b64 = "data:image/png;base64," + base64.b64encode(open(ICON, "rb").read()).decode()

PAGE = Template("""<!DOCTYPE html>
<html><head><meta charset="utf-8">
<style>
  * { margin:0; padding:0; box-sizing:border-box; }
  html,body { width:1080px; height:1440px; }
  body {
    font-family:"PingFang SC","Hiragino Sans GB","Microsoft YaHei",sans-serif;
    background:#F5F3EF; color:#1C1B19;
    -webkit-font-smoothing:antialiased;
    position:relative; overflow:hidden;
  }
  .wrap { position:absolute; inset:0; padding:96px 92px 52px; display:flex; flex-direction:column; }
  .center { margin:auto 0; }
  .blob { position:absolute; border-radius:50%; background:#E87626; opacity:.06; }
  .b1 { width:620px; height:620px; right:-240px; top:-260px; }
  .b2 { width:420px; height:420px; left:-180px; bottom:-160px; opacity:.04; }
  .kicker { font-size:26px; letter-spacing:3px; color:#E87626; font-weight:600; margin-bottom:26px; }
  .title { font-size:78px; font-weight:700; line-height:1.22; letter-spacing:-1px; }
  .title.sm { font-size:72px; }
  .sub { font-size:34px; color:#6B6A66; line-height:1.65; margin-top:26px; }
  .rule { width:88px; height:6px; background:#E87626; border-radius:3px; margin:38px 0 44px; }
  .foot { margin-top:36px; font-size:24px; color:#8E8C87; letter-spacing:1px; display:flex; justify-content:space-between; align-items:center; }
  .card { background:#fff; border-radius:26px; padding:38px 40px; margin-bottom:26px; box-shadow:0 3px 18px rgba(28,27,25,.05); }
  .card-top { display:flex; align-items:baseline; gap:22px; margin-bottom:14px; }
  .num { font-size:34px; font-weight:700; color:#E87626; font-variant-numeric:tabular-nums; letter-spacing:-1px; }
  .ct { font-size:38px; font-weight:600; line-height:1.35; }
  .cd { font-size:29px; color:#6B6A66; line-height:1.7; margin-left:66px; }
  .para { font-size:35px; line-height:1.95; color:#2C2B28; margin-bottom:30px; }
  .para.dim { color:#6B6A66; }
  .hero { display:flex; align-items:center; gap:32px; }
  .hero img { width:150px; height:150px; border-radius:34px; box-shadow:0 8px 30px rgba(232,118,38,.25); }
  .brand { font-size:106px; font-weight:700; letter-spacing:-2px; }
  .tag { display:inline-block; background:#FFF0E3; color:#C25E12; font-size:25px; padding:9px 20px; border-radius:999px; margin-right:12px; margin-top:10px; }
  .big { font-size:96px; font-weight:700; line-height:1.2; letter-spacing:-1px; }
  .accent { color:#E87626; }
</style></head>
<body>
  <div class="blob b1"></div><div class="blob b2"></div>
  <div class="wrap"><div class="center">$body</div><div class="foot">$foot</div></div>
</body></html>""")

pages = {}

# 1 封面
pages["1-封面"] = """
<div class="kicker">ANDROID TV · MOBILE</div>
<div class="hero">
  %s
  <div><div class="brand">myTVBox</div></div>
</div>
<div class="rule"></div>
<div class="title sm">一个 APK<br>装电视，也装手机</div>
<div class="sub">基于 TVBox 的安卓播放器<br>支持 Android 6.0 以上的机顶盒与手机</div>
<div style="margin-top:52px; font-size:27px; color:#8E8C87; letter-spacing:3px">点播 · 直播 · 网盘源 · 番剧</div>
""" % (('<img src="%s">' % icon_b64) if icon_b64 else "")

# 2 缘起
pages["2-缘起"] = """
<div class="kicker">为什么再做一个</div>
<div class="title sm">壳子很多<br>但顺手的不多</div>
<div class="rule"></div>
<div class="para">安卓平台上以 TVBox 为基础的壳子数不胜数，其中老大影视仓自然是佼佼者，但总觉得它的界面不是很易用，看着它的众多设置有些茫然。</div>
<div class="para">之前开发了鸿蒙版影视盒，由于无法支持 spider 类型站点，总是有点遗憾。</div>
<div class="para dim">于是又把 myTVBox 搬到了安卓平台上。</div>
"""

# 3 特点上
pages["3-特点上"] = """
<div class="kicker">六个特点 · 上</div>
<div class="title sm">把常用的<br>先做对</div>
<div class="rule"></div>
<div class="card">
  <div class="card-top"><span class="num">01</span><span class="ct">点播源与直播源分开处理</span></div>
  <div class="cd">直播源既可以跟随点播源设置，也可以在点播源不可用时，单独只用它的直播源。</div>
</div>
<div class="card">
  <div class="card-top"><span class="num">02</span><span class="ct">内置 default 空接口</span></div>
  <div class="cd">把载入的新接口里的好站点择优收录，保存一份只属于自己的资源站集合。失效的随时删除，不必在列表里碍眼。</div>
</div>
<div class="card">
  <div class="card-top"><span class="num">03</span><span class="ct">支持 Kazumi 规则</span></div>
  <div class="cd">只需输入规则名，就能载入众多番剧。</div>
</div>
"""

# 4 特点下
pages["4-特点下"] = """
<div class="kicker">六个特点 · 下</div>
<div class="title sm">剩下的<br>是细节</div>
<div class="rule"></div>
<div class="card">
  <div class="card-top"><span class="num">04</span><span class="ct">网盘 4K 链路跑通</span></div>
  <div class="cd">针对通过网盘分享 4K 内容的点播源跑通链路。设置页扫码登录后，即可使用百度 / 夸克 / UC / 阿里云盘分享的源，实测 4K 播放流畅。</div>
</div>
<div class="card">
  <div class="card-top"><span class="num">05</span><span class="ct">内置字幕可选</span></div>
  <div class="cd">默认关闭。电视上用菜单键唤出，手机上有字幕按钮。</div>
</div>
<div class="card">
  <div class="card-top"><span class="num">06</span><span class="ct">一包装两端</span></div>
  <div class="cd">电视端和手机端共用一个安装程序。分别针对四方向遥控器和触摸屏做了不同设计。</div>
</div>
"""

# 5 结尾
pages["5-结尾"] = """
<div class="kicker">适用</div>
<div class="big">Android <span class="accent">6.0</span><br>及以上</div>
<div class="rule"></div>
<div class="sub" style="font-size:36px">机顶盒、电视盒子、手机<br>同一个 APK，装上就能用</div>
<div style="margin-top:52px; font-size:30px; color:#6B6A66; line-height:1.9">遥控器按得动，手指也滑得顺。<br>装完不用再看开机广告。</div>
<div style="margin-top:40px">
  <span class="tag">四方向遥控器</span><span class="tag">触摸屏</span><span class="tag">网盘源</span><span class="tag">直播源</span>
</div>
"""

FOOTS = {"1-封面": "v1.1.1", "2-缘起": "01", "3-特点上": "02", "4-特点下": "03", "5-结尾": "v1.1.1"}

CHROME = "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
results = []
for name, body in pages.items():
    html = PAGE.substitute(body=body,
        foot='<span>myTVBox</span><span>' + FOOTS[name] + '</span>')
    hp = os.path.join(OUT, name + ".html")
    open(hp, "w", encoding="utf-8").write(html)
    png = os.path.join(OUT, name + ".png")
    subprocess.run([CHROME, "--headless=new", "--disable-gpu", "--no-sandbox", "--hide-scrollbars",
                    "--user-data-dir=/tmp/chrome-covers",
                    "--force-device-scale-factor=1", "--window-size=1080,1440",
                    "--virtual-time-budget=3000", "--screenshot=" + png,
                    "file://" + hp], capture_output=True)
    if os.path.exists(png):
        results.append((name, os.path.getsize(png)))
    else:
        results.append((name, "FAILED"))

for n, s in results:
    print(n, s)
