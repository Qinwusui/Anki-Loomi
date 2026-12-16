'use strict';
const $=id=>document.getElementById(id);
let session, admin, rotation;
const device=localStorage.loomiDevice ||= crypto.randomUUID();
const groups=[
 ['邮件 · SMTP',['smtp_host','主机'],['smtp_port','端口','number'],['smtp_user','账号'],['smtp_from','发件邮箱','email'],['smtp_password','密码','password']],
 ['音视频 · TURN',['turn_host','主机'],['turn_port','端口','number'],['turn_tls_port','TLS 端口','number'],['turn_shared_secret','共享密钥','password']],
 ['AI 服务 · Gemini Decision 2',['decision_key','API Key（留空保留，未设置时使用服务器环境变量）','password'],['decision_enabled','启用自动文字分析（仅限符合服务地区、年龄和数据使用条款的场景）','checkbox']],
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
 clearFinance();session=null;$('panel').hidden=$('logout').hidden=true;$('login').hidden=false;
 $('settings').reset();$('devices').replaceChildren();$('signin').reset();
}
async function api(path,method='GET',data,signal){
 if(session&&session.expires_at<=Date.now()/1000+30&&path!=='/auth/refresh'){
  rotation ||= api('/auth/refresh','POST',{refresh_token:session.refresh_token,device_id:device}).finally(()=>rotation=null);
  session=await rotation;
 }
 const headers={'Content-Type':'application/json'};
 if(session)headers.Authorization='Bearer '+session.access_token;
 const r=await fetch('/api/v1'+path,{method,headers,body:JSON.stringify(data),signal});
 if(r.status===401){reset();throw Error(path==='/auth/login'?'邮箱或密码错误':'登录已失效，请重新登录')}
 if(!r.ok&&path==='/admin/life-ai'&&r.status===400)throw Error('请检查功能和次数上限（1 至 100）');
 if(!r.ok&&path.startsWith('/admin/finance-ai')&&r.status===404)throw Error('账号不存在，请刷新后重试');
 if(!r.ok)throw Error(({400:'请检查填写内容及端口',403:'无权执行此操作',404:'设备已离线，请刷新',429:'尝试频繁，请稍后重试'})[r.status]||'服务暂不可用');
 return r.json();
}
function bind(id,action,after){
 const node=$(id);
 node.addEventListener(node.tagName==='FORM'?'submit':'click',async e=>{
  e.preventDefault();const button=e.submitter||node;button.disabled=true;notice();
  try{await action()}catch(err){if(err.name!=='AbortError')notice(err.message,true)}finally{button.disabled=false;after?.()}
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
 await refreshFinance();
}
/** @type {{enabled:boolean,key_configured:boolean,accounts:{user_id:string,email:string,test_mode:boolean}[]}|null} */
let financeState=null;
let financeRequest;
/** Remove account details and cancel pending requests on sign-out. */
function clearFinance(){
 financeRequest?.abort();
 $('lifeAI').hidden=true;
 $('lifeStatus').textContent='';
 $('lifeControls').replaceChildren();
 financeState=null;
 $('financeAI').hidden=true;
 $('financePaid').checked=false;
 $('financeAccount').replaceChildren();
}
/** Render only the selected account's mode and the effective provider approval. */
function renderFinance(){
 $('financeToggle').disabled=$('financeTestToggle').disabled=true;
 if(!financeState)return;
 $('financeAccount').disabled=false;
 const {enabled,key_configured,accounts}=financeState;
 $('financeStatus').textContent=enabled?'已启用':key_configured?'已关闭':'请先在服务配置中保存 Gemini 密钥';
 $('financePaidRow').hidden=enabled;
 $('financePaid').disabled=!key_configured;
 $('financeToggle').textContent=enabled?'关闭云分析':'启用云分析';
 $('financeToggle').disabled=!enabled&&(!key_configured||!$('financePaid').checked);
 const account=accounts.find(item=>item.user_id===$('financeAccount').value);
 const button=$('financeTestToggle');
 button.disabled=!account;
 button.setAttribute('aria-pressed',String(!!account?.test_mode));
 button.textContent=account?.test_mode?'关闭测试模式':'开启测试模式';
}
/** Refresh account choices without carrying a paid confirmation across keys.
 * @returns {Promise<void>} */
async function refreshFinance(){
 const select=$('financeAccount'),selected=select.value;
 clearFinance();
 renderFinance();
 financeRequest=new AbortController();
 const {signal}=financeRequest;
 const data=await api('/admin/finance-ai','GET',undefined,signal);
 signal.throwIfAborted();
 financeState=data;
 select.replaceChildren(new Option('请选择账号',''));
 for(const user of data.accounts){
  select.add(new Option((user.test_mode?'[测试] ':'')+user.email,user.user_id));
 }
 select.value=selected;
 $('financeAI').hidden=false;
 renderFinance();
 const life=await api('/admin/life-ai','GET',undefined,signal);
 if(!signal.aborted)renderLife(life,signal);
}
/** @typedef {{feature:string,label:string,window:string,enabled:boolean,limit:number,used:number,input_tokens:number,output_tokens:number}} LifePolicy */
/** Render server policy and usage without inserting labels as HTML.
 * @param {{enabled:boolean,features:LifePolicy[]}} data Full admin snapshot.
 * @param {AbortSignal} signal Scoped to the current key and login.
 */
function renderLife(data,signal){
 $('lifeStatus').textContent=data.enabled?'云分析已启用，按各项设置生效。':'云分析已关闭，可预先保存各项设置。';
 const controls=$('lifeControls');
 controls.replaceChildren();
 for(const item of data.features){
  const form=$('lifeFeature').content.querySelector('form').cloneNode(true);
  form.id='life-'+item.feature;
  form.querySelector('legend').textContent=item.label;
  form.querySelector('.lifeWindow').textContent=item.window+'上限（次）';
  form.querySelector('button').setAttribute('aria-label','保存'+item.label);
  updateLife(form,item);
  form.onsubmit=event=>{
   event.preventDefault();
   saveLife(form,item,signal);
  };
  controls.append(form);
 }
 $('lifeAI').hidden=false;
}
/** Populate one feature with the effective values returned by the server.
 * @param {HTMLFormElement} form Target feature.
 * @param {LifePolicy} item Saved policy and counters.
 */
function updateLife(form,item){
 form.elements.enabled.checked=item.enabled;
 form.elements.limit.value=item.limit;
 form.querySelector('.lifeUsed').textContent=item.used.toLocaleString('zh-CN')+' 次';
 form.querySelector('.lifeInput').textContent=item.input_tokens.toLocaleString('zh-CN');
 form.querySelector('.lifeOutput').textContent=item.output_tokens.toLocaleString('zh-CN');
}
/** Submit a single feature, preserving unsaved edits in other cards.
 * @param {HTMLFormElement} form Edited feature.
 * @param {LifePolicy} item Server identity for the edited rule.
 * @param {AbortSignal} signal Aborted on sign-out, key changes or reload.
 */
async function saveLife(form,item,signal){
 const fields=form.querySelector('fieldset');
 if(fields.disabled||signal.aborted)return;
 const data={feature:item.feature,enabled:form.elements.enabled.checked,limit:form.elements.limit.valueAsNumber};
 fields.disabled=true;
 notice();
 try{
  const result=await api('/admin/life-ai','PUT',data,signal);
  if(signal.aborted)return;
  const saved=result.features.find(rule=>rule.feature===item.feature);
  if(!saved)throw Error('功能列表已变更，请刷新后重试');
  updateLife(form,saved);
  notice('已保存'+item.label+'设置');
 }catch(err){
  if(!signal.aborted&&err.name!=='AbortError')notice(err.message,true);
 }finally{
  fields.disabled=false;
 }
}
$('financePaid').onchange=$('financeAccount').onchange=renderFinance;
/** Serialize edits from this console until the authoritative state has reloaded.
 * @param {string} path Relative admin endpoint.
 * @param {{enabled:boolean,paid_confirmed:boolean}|{test_mode:boolean}} data Explicit edit.
 * @returns {Promise<void>} */
async function editFinance(path,data){
 $('financeToggle').disabled=$('financeTestToggle').disabled=true;
 $('financeAccount').disabled=$('financePaid').disabled=true;
 const {signal}=financeRequest;
 await api(path,'PUT',data,signal);
 signal.throwIfAborted();
 await refreshFinance();
}
bind('financeToggle',async()=>{
 if($('settings').elements.decision_key.value&&!financeState.enabled)throw Error('请先保存密钥，再确认付费项目');
 const enabled=!financeState.enabled;
 await editFinance('/admin/finance-ai',{enabled,paid_confirmed:$('financePaid').checked});
 notice(enabled?'已启用账单云分析':'已关闭账单云分析');
},renderFinance);
bind('financeTestToggle',async()=>{
 const user=financeState.accounts.find(item=>item.user_id===$('financeAccount').value);
 const test_mode=!user.test_mode;
 if(test_mode&&!confirm('为 '+user.email+' 开启不限次数的账单与生活 AI 测试？模型调用仍会产生费用。'))return;
 await editFinance('/admin/finance-ai/accounts/'+encodeURIComponent(user.user_id),{test_mode});
 notice(test_mode?'已开启测试模式':'已关闭测试模式，继续使用原有正式额度');
},renderFinance);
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
 await refreshFinance();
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
