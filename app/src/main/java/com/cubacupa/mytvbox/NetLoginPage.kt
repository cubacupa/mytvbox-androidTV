package com.cubacupa.mytvbox

/**
 * 各网盘登录页的"直达地址 + 注入脚本"。
 *
 * 打开官方登录页、由官方页面自己种 cookie，只用 JS 把用户要点的几步自动化：
 *  - 夸克：二维码 canvas 被推广内容挤到视口外 → 用 toDataURL 导出成独立图片放居中浮层
 *  - UC：默认停在"微信扫码" → 自动点"UC扫码"，只认 broccoli.uc.cn 的 iframe 移居中
 *  - 阿里：首页要手点"登录" → 直达 /sign/in，二维码居中放大
 *
 * 浮层先显示"正在提取二维码…"，成功剥离后再换成"请用 App 扫码登录"。
 */
object NetLoginPage {

    fun url(key: String): String = when (key) {
        "ali" -> "https://www.aliyundrive.com/sign/in"
        else -> NetDiskLogin.diskOf(key)?.home ?: "https://pan.baidu.com/"
    }

    fun script(key: String): String = when (key) {
        "quark" -> CENTER_JS + QUARK_JS
        "uc" -> CENTER_JS + UC_JS
        "ali" -> CENTER_JS + ALI_JS
        else -> ""
    }

    // 公共浮层：先显示"正在提取…"，showImage(dataUrl)/moveNode(el) 成功后改成扫码提示。
    private val CENTER_JS = """
      function qrBox(){
        var box=document.getElementById('__qrbox');
        if(!box){
          box=document.createElement('div'); box.id='__qrbox';
          box.style.cssText='position:fixed;left:0;top:0;width:100vw;height:100vh;z-index:2147483647;'+
            'background:#fff;display:flex;align-items:center;justify-content:center;flex-direction:column';
          var spin=document.createElement('div');
          spin.textContent='正在提取二维码…';
          spin.id='__qrtip';
          spin.style.cssText='margin-top:18px;font-size:15px;color:#888';
          box.appendChild(spin);
          document.body.appendChild(box);
        }
        try{ document.body.style.overflow='hidden'; }catch(e){}
        return box;
      }
      function setTip(text){
        var tip=document.getElementById('__qrtip');
        if(tip){ tip.textContent=text; tip.style.color='#333'; }
      }
      function showImage(dataUrl){
        var box=qrBox();
        var img=box.querySelector('img');
        if(!img){ img=document.createElement('img'); box.insertBefore(img, box.firstChild); }
        img.style.cssText='width:260px;height:260px;max-width:86vw;max-height:64vh;object-fit:contain';
        img.src=dataUrl;
        setTip('请用网盘 App 扫码登录');
        return true;
      }
      function moveNode(el, size){
        var box=qrBox();
        if(el.parentNode===box && el.getAttribute('__placed')){ setTip('请用网盘 App 扫码登录'); return true; }
        el.style.cssText='width:'+size+'px;height:'+size+'px;max-width:86vw;max-height:64vh;'+
          'object-fit:contain;transform:none!important;margin:0!important;flex:none';
        el.setAttribute('__placed','1');
        box.insertBefore(el, box.firstChild);
        setTip('请用网盘 App 扫码登录');
        return true;
      }
      function snapCanvas(c, size){
        try{
          var d=c.toDataURL('image/png');
          if(d && d.length>200){ return showImage(d); }
        }catch(e){}
        return moveNode(c, size);  // 跨域污染时 toDataURL 失败，退回移动节点
      }
    """

    private val QUARK_JS = """
      (function(){
        if(window.__qrinjected) return; window.__qrinjected=1;
        qrBox();  // 立即显示"正在提取二维码…"
        function run(){
          try{
            var c=document.querySelector('.qrcode-display canvas')||document.querySelector('canvas');
            if(c && c.width>50){ return snapCanvas(c, 260); }
          }catch(e){}
          return false;
        }
        var n=0, t=setInterval(function(){ if(run()||++n>30) clearInterval(t); }, 400);
      })();
    """

    private val UC_JS = """
      (function(){
        if(window.__qrinjected) return; window.__qrinjected=1;
        qrBox();  // 立即显示"正在提取二维码…"
        function clickUcTab(){
          var ts=document.querySelectorAll('.header-tab');
          for(var i=0;i<ts.length;i++){
            if(ts[i].textContent.replace(/\s/g,'')==='UC扫码'){ ts[i].click(); return true; }
          }
          return false;
        }
        // 只认 UC扫码的 iframe（broccoli.uc.cn），微信是 drive.uc.cn/account/wxlogin
        function ucIframe(){
          var fs=document.querySelectorAll('iframe');
          for(var i=0;i<fs.length;i++){
            if((fs[i].src||'').indexOf('broccoli.uc.cn')>=0) return fs[i];
          }
          return null;
        }
        var clicked=false, n=0;
        var t=setInterval(function(){
          if(!clicked){ clicked=clickUcTab(); return; }  // 点完这轮先不抓，等 DOM 切过去
          var f=ucIframe();
          if(f && f.getBoundingClientRect().width>0){ moveNode(f, 260); clearInterval(t); return; }
          if(++n>40) clearInterval(t);
        }, 400);
      })();
    """

    private val ALI_JS = """
      (function(){
        if(window.__qrinjected) return; window.__qrinjected=1;
        qrBox();  // 立即显示"正在提取二维码…"
        function run(){
          try{
            var c=document.querySelector('.qrcode-box canvas')||document.querySelector('canvas.qrcode')||document.querySelector('canvas');
            if(c && c.width>100){ return snapCanvas(c, 260); }
          }catch(e){}
          return false;
        }
        var n=0, t=setInterval(function(){ if(run()||++n>30) clearInterval(t); }, 400);
      })();
    """
}
