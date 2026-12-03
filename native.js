/* Android app bridge.
   Inside the Android app the phone injects window.HPONative before this runs. In a browser it is
   absent and this file does nothing, so the web version behaves exactly as before.
   What it does in the app: file saves go to Downloads, "Send PDF" opens the Android share sheet,
   report preview opens in its own screen, the GPS screen-awake request is honoured natively, and GPS
   runs are tracked by a phone-side service so they keep recording with the screen off. */
(function(){
  var N=window.HPONative; if(!N) return;
  window.HPO_NATIVE=true;

  // Hand a Blob to the phone in pieces (a backup with photos can be many MB).
  async function send(blob,name,action){
    var id=N.begin(String(name||'file'),blob.type||'application/octet-stream'); if(!id) return false;
    var CH=384*1024;
    for(var o=0;o<blob.size;o+=CH){
      var buf=new Uint8Array(await blob.slice(o,o+CH).arrayBuffer()), s='';
      for(var i=0;i<buf.length;i+=0x8000) s+=String.fromCharCode.apply(null,buf.subarray(i,i+0x8000));
      if(!N.append(id,btoa(s))) return false;
    }
    return N.finish(id,action);
  }

  // Remember the Blob behind each blob: address so a download or preview can be passed across.
  var reg=new Map(), mk=URL.createObjectURL.bind(URL), rv=URL.revokeObjectURL.bind(URL);
  URL.createObjectURL=function(o){ var u=mk(o); if(o instanceof Blob){ reg.set(u,o); if(reg.size>6) reg.delete(reg.keys().next().value); } return u; };
  URL.revokeObjectURL=function(u){ reg.delete(u); rv(u); };

  var click=HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click=function(){
    var b=reg.get(this.href);
    if(b){ send(b,this.getAttribute('download')||'report.html',this.hasAttribute('download')?'save':'open'); return; }
    return click.call(this);
  };
  var wopen=window.open;
  window.open=function(u){
    var b=reg.get(String(u));
    if(b){ send(b,'report.html','open'); return {closed:false,close:function(){},focus:function(){}}; }
    return wopen.apply(window,arguments);
  };

  function def(k,v){ try{ Object.defineProperty(navigator,k,{value:v,configurable:true,writable:true}); }catch(e){} }
  def('canShare',function(d){ return !!(d&&((d.files&&d.files.length)||d.text||d.url)); });
  def('share',async function(d){
    if(d&&d.files&&d.files.length){ var f=d.files[0]; if(!(await send(f,f.name,'share'))) throw new Error('share failed'); return; }
    if(d&&(d.text||d.url)){ N.shareText(String(d.title||''),String(d.text||d.url)); return; }
    throw new TypeError('nothing to share');
  });
  def('wakeLock',{request:async function(){
    N.keepAwake(true);
    var ls=[], s={released:false,type:'screen',
      addEventListener:function(t,f){ if(t==='release') ls.push(f); }, removeEventListener:function(t,f){ ls=ls.filter(function(x){ return x!==f; }); },
      release:async function(){ if(s.released) return; s.released=true; N.keepAwake(false); ls.forEach(function(f){ try{ f({type:'release'}); }catch(e){} }); }};
    return s;
  }});

  // GPS runs: the phone tracks in a background service so the route keeps recording with the screen off.
  // The app's own code is unchanged: it still calls watchPosition, and the fixes arrive from the service.
  if(N.runStart&&navigator.geolocation){
    var geo=navigator.geolocation, watch0=geo.watchPosition.bind(geo), clear0=geo.clearWatch.bind(geo), onFix=null, onErr=null;
    window.hpoFix=function(p){ if(onFix) onFix({coords:{latitude:p.la,longitude:p.lo,accuracy:p.ac,altitude:p.al,altitudeAccuracy:null,heading:null,speed:p.sp},timestamp:p.t,hpoT:p.t}); };
    window.hpoFixErr=function(code){ if(onErr) onErr({code:code,message:''}); };
    geo.watchPosition=function(ok,err,opt){
      var started=false; try{ started=!!N.runStart(); }catch(e){}
      if(!started) return watch0(ok,err,opt);
      onFix=ok; onErr=err||null; window.HPO_RUN=true; return 'hpo-native';
    };
    geo.clearWatch=function(id){
      if(id==='hpo-native'){ onFix=onErr=null; window.HPO_RUN=false; try{ N.runStop(); }catch(e){} return; }
      return clear0(id);
    };
  }
})();
