'use strict';
const $=id=>document.getElementById(id);
let session, admin, rotation;
const device=localStorage.loomiDevice ||= crypto.randomUUID();
const groups=[
 ['邮件 · SMTP',['smtp_host','主机'],['smtp_port','端口','number'],['smtp_user','账号'],['smtp_from','发件邮箱','email'],['smtp_password','密码','password']],
 ['音视频 · TURN',['turn_host','主机'],['turn_port','端口','number'],['turn_tls_port','TLS 端口','number'],['turn_shared_secret','共享密钥','password']],
 ['AI 服务 · Gemini Decision 2',['decision_key','API Key（留空保留，未设置时使用服务器环境变量）','password'],['decision_enabled','启用本轮文字分析（仅限符合服务地区、年龄和数据使用条款的场景，需双方同意）','checkbox']],
 ['天气与地图',['weather_provider','天气服务','select'],['weather_host','和风天气 API 主机'],['weather_key','天气密钥','password'],['map_provider','地图服务'],['map_key','地图密钥','password']]
];
for(const [title,...items] of groups){
 const box=document.createElement('fieldset'),legend=document.createElement('legend');
 legend.textContent=title;box.append(legend);
 for(const [name,label,type='text'] of items){
  const l=document.createElement('label'),x=document.createElement(type==='select'?'select':'input');
  if(type==='select'){x.add(new Option('Open-Meteo','open-meteo'));x.add(new Option('和风天气','qweather'))}
  else x.type=type;
  if(type==='number'){x.min=1;x.max=65535;x.required=true}
  if(type==='password'){x.autocomplete='new-password';x.placeholder='留空保留'}
  l.textContent=label;x.name=name;l.append(x);box.append(l);
 }
 $('fields').append(box);
}
function notice(text='',error=false){$('notice').textContent=text;$('notice').classList.toggle('error',error)}
function reset(){
 session=null;$('panel').hidden=$('logout').hidden=true;$('login').hidden=false;
 $('settings').reset();$('devices').replaceChildren();$('signin').reset();
}
async function api(path,method='GET',data){
 if(session&&session.expires_at<=Date.now()/1000+30&&path!=='/auth/refresh'){
  rotation ||= api('/auth/refresh','POST',{refresh_token:session.refresh_token,device_id:device}).finally(()=>rotation=null);
  session=await rotation;
 }
 const headers={'Content-Type':'application/json'};
 if(session)headers.Authorization='Bearer '+session.access_token;
 const r=await fetch('/api/v1'+path,{method,headers,body:JSON.stringify(data)});
 if(r.status===401){reset();throw Error(path==='/auth/login'?'邮箱或密码错误':'登录已失效，请重新登录')}
 if(!r.ok)throw Error(({400:'请检查填写内容及端口',403:'无权执行此操作',404:'设备已离线，请刷新',429:'尝试频繁，请稍后重试'})[r.status]||'服务暂不可用');
 return r.json();
}
function bind(id,action){
 const node=$(id);
 node.addEventListener(node.tagName==='FORM'?'submit':'click',async e=>{
  e.preventDefault();const button=e.submitter||node;button.disabled=true;notice();
  try{await action()}catch(err){notice(err.message,true)}finally{button.disabled=false}
 });
}
const url=()=>admin?'/admin/devices':'/devices';
async function refresh(){
 const rows=await api(url());$('devices').replaceChildren();
 for(const d of rows){
  const row=document.createElement('div'),info=document.createElement('div'),meta=document.createElement('span'),btn=document.createElement('button');
  row.className='device';info.textContent=(d.device_name||d.device_id)+(d.id===session.session_id?' · 当前设备':'');
  meta.textContent=[d.email,d.device_os,d.last_ip].filter(Boolean).join(' · ');info.append(meta);
  btn.className='kick';btn.textContent='下线';btn.onclick=async()=>{
   if(!confirm('确认下线此设备？'))return;
   try{await api(url()+'/'+d.id,'DELETE');if(d.id===session.session_id)reset();else await refresh()}catch(err){notice(err.message,true)}
  };
  row.append(info,btn);$('devices').append(row);
 }
 if(!admin)return;
 const h=await api('/admin/health');$('metrics').replaceChildren();
 for(const [k,v] of [['数据库',h.database==='ok'?'正常':'异常'],['在线设备',h.online_devices],['堆内存',(h.heap_bytes/1048576).toFixed(1)+' MiB'],['域名',h.domain||'本地']]){
  const cell=document.createElement('div'),val=document.createElement('b');cell.textContent=k;val.textContent=v;cell.append(val);$('metrics').append(cell);
 }
}
bind('signin',async()=>{
 const data=Object.fromEntries(new FormData($('signin')));
 session=await api('/auth/login','POST',{...data,device_id:device,device_name:'Web 管理台',device_os:navigator.platform});
 $('signin').reset();admin=session.user.role==='admin';
 $('role').textContent=admin?'ADMIN / 管理员':'ACCOUNT / 个人账户';$('welcome').textContent=session.user.email;
 $('scope').textContent=admin?'全部设备':'我的设备';
 $('health').hidden=$('providers').hidden=!admin;$('panel').hidden=$('logout').hidden=false;$('login').hidden=true;
 if(admin){const s=await api('/admin/settings');for(const [k,v] of Object.entries(s)){const x=$('settings').elements[k];if(x.type==='checkbox')x.checked=!!v;else x.value=v}}
 await refresh();
});
bind('settings',async()=>{
 const s=Object.fromEntries(new FormData($('settings')));
 s.decision_enabled=$('settings').elements.decision_enabled.checked;
 for(const k in s)if(k.endsWith('_port'))s[k]=Number(s[k]);
 await api('/admin/settings','PUT',s);
 for(const x of document.querySelectorAll('#settings input[type=password]'))x.value='';
 notice('已保存，下次请求生效');
});
bind('demoDecision',async()=>{
 const result=await api('/admin/decision/demo','POST',{});
 notice('本地模拟 · 推荐'+result.label+'，匹配分 '+result.score+'。未联网调用模型，未写入聊天。');
});
bind('tryDecision',async()=>{
 if($('settings').elements.decision_key.value)throw Error('请先保存密钥再测试');
 await api('/admin/decision/test','POST',{});notice('Gemini Decision 2 试连成功，仅使用虚构的颜色偏好');
});
bind('reload',refresh);
bind('logout',async()=>{try{await api(url()+'/'+session.session_id,'DELETE')}finally{reset()}});
bind('theme',()=>document.documentElement.classList.toggle('dark'));
