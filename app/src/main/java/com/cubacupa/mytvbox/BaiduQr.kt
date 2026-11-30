package com.cubacupa.mytvbox

/**
 * 百度网盘二维码登录页：绕开 pan.baidu.com 首页「点去登录 → 拖动找二维码」那套页面，
 * 打开登录页直接显示二维码，扫码后自动完成登录。
 *
 * 三步全部在 WebView 的 passport.baidu.com 域下用 JS fetch 完成，保证同一 session：
 * 1. getqrcode  拿 sign + 二维码图片地址
 * 2. channel/unicast 轮询，扫码后拿 channel_v（里面的 v 才是凭证）
 * 3. qrbdusslogin?v=... 从响应 JSON 解析 bduss/ptoken/stoken
 *
 * 关键：getqrcode 若放到 OkHttp 发、后两步放 WebView 发，两边 BAIDUID 不同，
 * qrbdusslogin 会返回 310005「验证信息已过期」。必须同源同 WebView。
 */
object BaiduQr {

    const val BASE = "https://passport.baidu.com/"

    /** 自包含登录页：JS 在 passport.baidu.com 域下走完整个 QR 登录流程 */
    fun buildHtml(): String = """<!DOCTYPE html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<style>
 body{margin:0;background:#fff;color:#222;font-family:sans-serif;display:flex;flex-direction:column;
      align-items:center;justify-content:center;min-height:100vh}
 #qr{width:245px;height:245px;border:1px solid #eee}
 #tip{font-size:14px;color:#555;margin:18px 20px 0;text-align:center}
 #st{font-size:13px;color:#999;margin-top:10px}
</style></head><body>
<img id="qr" src="">
<div id="tip">请用百度网盘 App 扫码登录</div>
<div id="st">正在获取二维码…</div>
<script>
(function(){
  var st=document.getElementById('st'), qr=document.getElementById('qr');
  function lg(t,m){ if(window.QrDone&&window.QrDone.log) window.QrDone.log(t,m); }
  function sleep(ms){ return new Promise(function(r){ setTimeout(r,ms); }); }
  function jsonp(t){ var i=t.indexOf('{'), j=t.lastIndexOf('}');
    if(i<0||j<i) return null; try{ return JSON.parse(t.substring(i,j+1)); }catch(e){ return null; } }
  function grab(obj,name){ var re=new RegExp('"'+name+'"\\s*:\\s*"([^"]+)"');
    var m=re.exec(obj); return m?m[1]:''; }
  function uuid(){ return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g,function(c){
    var r=Math.random()*16|0, v=c==='x'?r:(r&0x3|0x8); return v.toString(16); }); }
  var GID=uuid();

  async function init(){
    try{
      var ms=Date.now(), sec=Math.floor(ms/1000);
      var logPage=encodeURIComponent('traceId:pc_loginv5_'+sec+',logPage:loginv5');
      var gr=await fetch('https://passport.baidu.com/v2/api/getqrcode?lp=pc&qrloginfrom=pc&gid='+encodeURIComponent(GID)+
        '&apiver=v3&tt='+ms+'&tpl=netdisk&logPage='+logPage+'&_='+ms+'&callback=cb',
        {credentials:'include'}).then(function(r){return r.text();});
      lg('getqrcode', gr.substring(0,400));
      var g=jsonp(gr);
      if(!g||!g.sign||!g.imgurl){ st.textContent='二维码获取失败，请检查网络'; return; }
      qr.src = g.imgurl.indexOf('http')===0 ? g.imgurl : 'https://'+g.imgurl;
      st.textContent='等待扫码…';
      loop(g.sign);
    }catch(e){ lg('initERR', String(e)); st.textContent='二维码获取失败，请检查网络'; }
  }

  async function loop(sign){
    while(true){
      var ok=false;
      try{
        var ms=Date.now();
        var t=await fetch('https://passport.baidu.com/channel/unicast?channel_id='+sign+
          '&gid='+encodeURIComponent(GID)+'&tpl=netdisk&_sdkFrom=1&apiver=v3&tt='+ms+'&_='+ms+'&callback=cb',
          {credentials:'include'}).then(function(r){return r.text();});
        lg('unicast', t.substring(0,600));
        var o=jsonp(t);
        if(o&&o.channel_v && o.channel_v!=='null'){
          st.textContent='扫码成功，正在登录…';
          var cv=jsonp(o.channel_v)||JSON.parse(o.channel_v);
          var vv=cv.v||'';
          lg('channel_v.v', vv.substring(0,300));
          // 影视仓：channel_v.v 里形如 "bduss=xxx"，正则提取
          var mb=/bduss=([^;\s]+)/.exec(vv);
          var bdussSeed=mb?mb[1]:vv;   // 兜底：若只是 hash 就直接拿它试
          lg('bdussSeed', bdussSeed.substring(0,120));
          var now=Date.now(), sec=Math.floor(now/1000);
          var u=encodeURIComponent('https://pan.baidu.com/disk/main#/index?category=all');
          var qs='&bduss='+encodeURIComponent(bdussSeed)+'&u='+u+
            '&loginVersion=v5&qrcode=1&tpl=netdisk&maskId=&fileId=&apiver=v3&tt='+now+
            '&traceid=&time='+sec+'&alg=v3&elapsed=1';
          var resp=await fetch('https://passport.baidu.com/v3/login/main/qrbdusslogin?v='+now+qs,
            {credentials:'include'}).then(function(r){return r.text();});
          lg('qrbdusslogin', resp.substring(0,800));
          var bduss=grab(resp,'bduss'), ptoken=grab(resp,'ptoken'), stoken=grab(resp,'stoken');
          lg('parsed', 'bduss='+bduss.length+' ptoken='+ptoken.length+' stoken='+stoken.length);
          if(bduss){
            if(window.QrDone) window.QrDone.setBduss(bduss, ptoken, stoken);
            ok=true;
          } else {
            var c=document.cookie||'';
            lg('doccookie', c.substring(0,400));
            var mc=/BDUSS=([^;\s]+)/.exec(c);
            if(mc){ if(window.QrDone) window.QrDone.setBduss(mc[1],'',''); ok=true; }
          }
        }
      }catch(e){ lg('ERR', String(e)); }
      if(ok){ st.textContent='登录完成'; if(window.QrDone) window.QrDone.done(); break; }
      st.textContent='等待扫码…';
      await sleep(1500);
    }
  }
  init();
})();
</script></body></html>"""
}
