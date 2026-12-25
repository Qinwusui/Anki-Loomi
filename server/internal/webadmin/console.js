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
 clearUpdates();clearFinance();clearFestival();session=null;$('panel').hidden=$('logout').hidden=true;$('login').hidden=false;
 $('settings').reset();$('devices').replaceChildren();$('signin').reset();
}
async function api(path,method='GET',data,signal){
 if(session&&session.expires_at<=Date.now()/1000+30&&path!=='/auth/refresh'){
  rotation ||= api('/auth/refresh','POST',{refresh_token:session.refresh_token,device_id:device}).finally(()=>rotation=null);
  const renewed=await rotation;
  signal?.throwIfAborted();
  session=renewed;
 }
 // For signed binary uploads the browser supplies the multipart boundary.
 const multipart=data instanceof FormData;
 const headers=multipart?{}:{'Content-Type':'application/json'};
 if(session)headers.Authorization='Bearer '+session.access_token;
 const r=await fetch('/api/v1'+path,{method,headers,body:multipart?data:JSON.stringify(data),signal});
 if(r.status===401){reset();throw Error(path==='/auth/login'?'邮箱或密码错误':'登录已失效，请重新登录')}
 if(!r.ok&&path.startsWith('/admin/updates')){
  const invalid=path.endsWith('/upload')?'请检查渠道、文件内容和两份签名配置是否匹配':'请检查灰度比例和账号、设备的 UUID';
  throw Error(({400:invalid,403:'仅管理员可操作',404:'版本不存在，请刷新',409:'版本号重复或状态已变化，请刷新后检查',
   413:'文件超出上传限制',429:'尝试频繁，请稍后重试',503:'更新服务不可用，请检查渠道签名证书和存储配置'})[r.status]||'版本服务暂不可用');
 }
 if(!r.ok&&path==='/admin/festival-theme'&&r.status===400)throw Error('请检查节日日期、天数范围或自定义起止日期');
 if(!r.ok&&path==='/admin/life-ai'&&r.status===400)throw Error('请检查功能开关');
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
 await refreshFestival();
}
/** @typedef {{id:string,name:string,mode:'auto'|'force_on'|'off',calendar?:'gregorian'|'lunar',month:number,day:number,days_before:number,days_after:number,start_date?:string,end_date?:string}} FestivalRule */
const LUNAR_YEARS={
 2024:[2,10,0,0x06D2],2025:[1,29,6,0x0EA5],2026:[2,17,0,0x0725],2027:[2,6,0,0x064B],
 2028:[1,26,5,0x0C97],2029:[2,13,0,0x0CAB],2030:[2,3,0,0x055A],2031:[1,23,3,0x0AD6],
 2032:[2,11,0,0x0B69],2033:[1,31,11,0x1752],2034:[2,19,0,0x0B52],2035:[2,8,0,0x0B25],
 2036:[1,28,6,0x1A4B],2037:[2,15,0,0x0A4B],2038:[2,4,0,0x04AB],2039:[1,24,5,0x055B],
 2040:[2,12,0,0x05AD],2041:[2,1,0,0x0B6A],2042:[1,22,2,0x1B52],2043:[2,10,0,0x0D92],
 2044:[1,30,7,0x1D25],2045:[2,17,0,0x0D25],2046:[2,6,0,0x0A55],2047:[1,26,5,0x14AD],
 2048:[2,14,0,0x04B6],2049:[2,2,0,0x05B5],2050:[1,23,3,0x0DAA],2051:[2,11,0,0x0EC9]
};
/** 将 2024–2051 范围内的农历非闰月日期换算为 UTC 日期。
 * @param {number} lunarYear
 * @param {number} lunarMonth
 * @param {number} lunarDay
 * @returns {Date|null}
 */
function lunarToGregorian(lunarYear,lunarMonth,lunarDay){
 const entry=LUNAR_YEARS[lunarYear];
 if(!entry||lunarMonth<1||lunarMonth>12||lunarDay<1||lunarDay>30)return null;
 const [cnyMonth,cnyDay,leapMonth,mask]=entry;
 let slot=0,offset=0;
 for(let m=1;m<=lunarMonth;m++){
  const len=((mask>>>slot)&1)===1?30:29;
  if(m===lunarMonth){
   const day=Math.min(lunarDay,len);
   return new Date(Date.UTC(lunarYear,cnyMonth-1,cnyDay+offset+day-1));
  }
  offset+=len;slot++;
  if(leapMonth===m){
   offset+=((mask>>>slot)&1)===1?30:29;slot++;
  }
 }
 return null;
}
/** @type {{version:number,updated_at:number,festivals:FestivalRule[]}|null} */
let festivalState=null;
let festivalRequest;
/** Reset festival controls and abort in-flight admin requests on logout. */
function clearFestival(){
 festivalRequest?.abort();
 festivalRequest=null;
 festivalState=null;
 $('festivalTheme').hidden=true;
 $('festivalStatus').textContent='';
 $('festivalList').replaceChildren();
}
/** Format a concise preview of the effective window for one rule.
 * @param {HTMLFieldSetElement} card
 * @param {FestivalRule} rule
 */
function updateFestivalSummary(card,rule){
 const mode=card.elements?.mode?.value??card.querySelector('[name=mode]').value;
 const calendar=card.querySelector('[name=calendar]')?.value||rule.calendar||'gregorian';
 const start=card.querySelector('[name=start_date]').value.trim();
 const end=card.querySelector('[name=end_date]').value.trim();
 const month=Number(card.querySelector('[name=month]').value)||rule.month;
 const day=Number(card.querySelector('[name=day]').value)||rule.day;
 const before=Math.max(0,Number(card.querySelector('[name=days_before]').value)||0);
 const after=Math.max(0,Number(card.querySelector('[name=days_after]').value)||0);
 const summary=card.querySelector('.festivalSummary');
 if(mode==='force_on'){summary.textContent='当前为强制开启模式，将持续展示节日主题直至管理员改回。';return}
 if(mode==='off'){summary.textContent='当前为强制关闭模式，所有客户端将恢复个人主题色。';return}
 if(start&&end){summary.textContent=`自定义窗口：${start} ～ ${end} 生效（含首尾两天）。`;return}
 const fmt=d=>`${d.getUTCMonth()+1} 月 ${d.getUTCDate()} 日`;
 if(calendar==='lunar'){
  const now=new Date();
  const todayUtc=Date.UTC(now.getFullYear(),now.getMonth(),now.getDate());
  let picked=null;
  for(const y of [now.getFullYear(),now.getFullYear()+1,now.getFullYear()-1]){
   const anchor=lunarToGregorian(y,month,day);
   if(!anchor)continue;
   const first=new Date(anchor.getTime()-before*86400000);
   const last=new Date(anchor.getTime()+after*86400000);
   if(last.getTime()>=todayUtc){picked={first,last,restore:new Date(anchor.getTime()+(after+1)*86400000)};break}
  }
  if(!picked){summary.textContent=`自动窗口（农历 ${month} 月 ${day} 日）：当前超出内置 2024–2051 农历范围，请使用自定义公历起止日期。`;return}
  summary.textContent=`自动窗口（农历 ${month} 月 ${day} 日）：${picked.first.getUTCFullYear()} 年 ${fmt(picked.first)} ～ ${fmt(picked.last)} 生效，${fmt(picked.restore)} 自动恢复。`;
  return;
 }
 const anchor=new Date(Date.UTC(2026,month-1,day));
 const first=new Date(anchor.getTime()-before*86400000);
 const last=new Date(anchor.getTime()+after*86400000);
 const restore=new Date(anchor.getTime()+(after+1)*86400000);
 summary.textContent=`自动窗口：每年 ${fmt(first)} ～ ${fmt(last)} 生效，${fmt(restore)} 自动恢复。`;
}
/** Populate festival rule cards from authoritative server state.
 * @param {{version:number,updated_at:number,festivals:FestivalRule[]}} data
 */
function renderFestival(data){
 festivalState=data;
 const list=$('festivalList');
 list.replaceChildren();
 for(const rule of data.festivals||[]){
  const card=$('festivalRuleCard').content.querySelector('fieldset').cloneNode(true);
  card.dataset.festivalId=rule.id;
  card.querySelector('legend').textContent=`${rule.name} · ${rule.id}`;
  card.querySelector('[name=mode]').value=rule.mode;
  card.querySelector('[name=calendar]').value=rule.calendar||'gregorian';
  card.querySelector('[name=month]').value=String(rule.month);
  card.querySelector('[name=day]').value=String(rule.day);
  card.querySelector('[name=days_before]').value=String(rule.days_before);
  card.querySelector('[name=days_after]').value=String(rule.days_after);
  card.querySelector('[name=start_date]').value=rule.start_date||'';
  card.querySelector('[name=end_date]').value=rule.end_date||'';
  for(const input of card.querySelectorAll('input,select')){
   input.addEventListener('input',()=>updateFestivalSummary(card,rule));
   input.addEventListener('change',()=>updateFestivalSummary(card,rule));
  }
  updateFestivalSummary(card,rule);
  list.append(card);
 }
 $('festivalTheme').hidden=false;
}
/** Load the current festival theme rules for administrators.
 * @returns {Promise<void>}
 */
async function refreshFestival(){
 if(!admin||!session)return;
 festivalRequest?.abort();
 festivalRequest=new AbortController();
 const {signal}=festivalRequest;
 $('festivalTheme').hidden=false;
 $('festivalStatus').textContent='正在加载…';
 try{
  const data=await api('/admin/festival-theme','GET',undefined,signal);
  if(signal.aborted)return;
  renderFestival(data);
  $('festivalStatus').textContent=data.updated_at?`上次更新：${new Date(data.updated_at*1000).toLocaleString('zh-CN')}`:'当前使用默认配置';
 }catch(err){
  if(!signal.aborted&&err.name!=='AbortError')$('festivalStatus').textContent=err.message;
 }
}
/** Collect edited rules from DOM without mutating unknown IDs.
 * @returns {{version:number,updated_at:number,festivals:FestivalRule[]}}
 */
function readFestivalForm(){
 const base=festivalState?.festivals||[];
 const cards=Array.from($('festivalList').querySelectorAll('fieldset.festivalCard'));
 return {
  version:1,
  updated_at:festivalState?.updated_at||0,
  festivals:cards.map((card,idx)=>{
   const rule=base[idx];
   const item={
    id:rule.id,
    name:rule.name,
    mode:card.querySelector('[name=mode]').value,
    calendar:card.querySelector('[name=calendar]').value||'gregorian',
    month:Number(card.querySelector('[name=month]').value),
    day:Number(card.querySelector('[name=day]').value),
    days_before:Number(card.querySelector('[name=days_before]').value),
    days_after:Number(card.querySelector('[name=days_after]').value)
   };
   const start=card.querySelector('[name=start_date]').value.trim();
   const end=card.querySelector('[name=end_date]').value.trim();
   if(start||end){item.start_date=start;item.end_date=end}
   return item;
  })
 };
}
bind('festivalReload',refreshFestival);
bind('festivalForm',async()=>{
 const payload=readFestivalForm();
 const saved=await api('/admin/festival-theme','PUT',payload,festivalRequest?.signal);
 renderFestival(saved);
 $('festivalStatus').textContent=`已保存：${new Date(saved.updated_at*1000).toLocaleString('zh-CN')}`;
 notice('节日主题配置已保存');
});
bind('festivalReset',async()=>{
 const payload={version:1,updated_at:festivalState?.updated_at||0,festivals:[
  {id:'christmas',name:'圣诞节',mode:'auto',calendar:'gregorian',month:12,day:25,days_before:3,days_after:3},
  {id:'new_year',name:'元旦',mode:'auto',calendar:'gregorian',month:1,day:1,days_before:3,days_after:3},
  {id:'valentines',name:'情人节',mode:'auto',calendar:'gregorian',month:2,day:14,days_before:3,days_after:3},
  {id:'spring_festival',name:'春节',mode:'auto',calendar:'lunar',month:1,day:1,days_before:3,days_after:3}
 ]};
 const saved=await api('/admin/festival-theme','PUT',payload,festivalRequest?.signal);
 renderFestival(saved);
 $('festivalStatus').textContent='已恢复默认（圣诞 12/22～12/28、元旦 12/29～1/4、情人节 2/11～2/17、春节农历正月初一 ±3 天）';
 notice('已恢复全部节日主题默认窗口');
});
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
/** @typedef {{feature:string,label:string,enabled:boolean,used:number,input_tokens:number,output_tokens:number}} LifePolicy */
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
 const data={feature:item.feature,enabled:form.elements.enabled.checked};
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
 if(test_mode&&!confirm('为 '+user.email+' 开启独立的账单与生活 AI 测试？模型调用仍会产生费用。'))return;
 await editFinance('/admin/finance-ai/accounts/'+encodeURIComponent(user.user_id),{test_mode});
 notice(test_mode?'已开启测试模式':'已关闭测试模式，恢复正式数据');
},renderFinance);
bind('signin',async()=>{
 const data=Object.fromEntries(new FormData($('signin')));
 session=await api('/auth/login','POST',{...data,device_id:device,device_name:'Web 管理台',device_os:navigator.platform});
 $('signin').reset();admin=session.user.role==='admin';
 $('role').textContent=admin?'ADMIN / 管理员':'ACCOUNT / 个人账户';$('welcome').textContent=session.user.email;
 $('scope').textContent=admin?'全部设备':'我的设备';
 $('health').hidden=$('providers').hidden=!admin;$('panel').hidden=$('logout').hidden=false;$('login').hidden=true;
 if(admin)manageUpdates();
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

/** @typedef {{id:number,channel:'debug'|'release',version:number,versionName:string,patchVersion:number,
 * patchMode:''|'silent'|'prompt'|'force',patchBaseId:string,size:number,sha256:string,changelog:string,
 * status:'draft'|'published'|'paused'|'withdrawn',createdAt:number,updatedAt:number,cleaned:boolean,
 * percent:number,devices:string[]|null,accounts:string[]|null,events:Record<string,number>|null,
 * failures:Record<string,number>|null,lastFailure:string,reportingDevices:number,failedDevices:number,rollbackDevices:number}} UpdateItem */
/** @typedef {{items:UpdateItem[],channels:Record<string,boolean>,tokenActive:boolean,storageBytes:number,
 * distribution:{channel:string,version:number,patchVersion:number,devices:number}[]}} UpdateDashboard */

let updateRequest;
/** @type {UpdateDashboard|null} Admin snapshot cleared on sign-out. */
let updateData=null;

/** Clear the one-time upload credential without writing to browser storage. */
function dismissUploadToken(){
 $('updateSecret').value='';
 $('updateSecret').hidden=$('updateReveal').hidden=true;
}

/** Cancel uploads and remove all admin-only data on logout or navigation. */
function clearUpdates(){
 updateRequest?.abort();
 updateRequest=null;
 updateData=null;
 dismissUploadToken();
 $('updates').hidden=$('updateContent').hidden=true;
 $('updateTools').open=false;
 $('updateChannel').value='release';
 $('updateUpload').reset();
 $('updateList').replaceChildren();
 $('updateDistribution').replaceChildren();
 for(const id of ['updateStatus','updateCount','updatePin','updateTokenState','updateStorage'])$(id).textContent='';
}

/** @param {string} text Visible, non-sensitive feedback. @param {boolean} error */
function updateNotice(text,error=false){
 $('updateStatus').textContent=text;
 $('updateStatus').classList.toggle('error',error);
}

/** Serialize release actions and refresh authoritative state before enabling controls.
 * @param {string} path Relative action; empty for refresh.
 * @param {string} method HTTP verb.
 * @param {FormData|object} [data] Multipart upload or rollout parameters.
 * @param {string} done Completion notice.
 * @returns {Promise<void>} */
async function manageUpdates(path='',method='GET',data,done=''){
 if(!admin||!session||updateRequest)return;
 updateRequest=new AbortController();
 const {signal}=updateRequest;
 $('updates').hidden=false;
 $('updateControls').disabled=true;
 dismissUploadToken();
 updateNotice(path==='/upload'?'正在上传并校验签名…':'正在更新…');
 let completed=false;
 try{
  if(path){
   const result=await api('/admin/updates'+path,method,data,signal);
   signal.throwIfAborted();
   completed=true;
   if(path==='/token'){
    updateData.tokenActive=method==='POST';
    renderUploadToken(result.token);
    updateNotice(done);
    return;
   }
   if(path==='/upload')$('updateUpload').reset();
  }
  const snapshot=await api('/admin/updates','GET',undefined,signal);
  signal.throwIfAborted();
  updateData=snapshot;
  renderUpdates();
  updateNotice(done);
 }catch(err){
  // This is the UI event boundary. Never write into a subsequent session.
  if(signal.aborted){
   if(err.name!=='AbortError'&&!session)notice(err.message,true);
   return;
  }
  if(!path||completed){
   updateData=null;
   $('updateContent').hidden=true;
  }
  const message=err instanceof TypeError?'网络连接失败，请刷新版本后再试':err.message;
  updateNotice((completed?done+' 刷新失败，请刷新版本。':'')+message,true);
 }finally{
  if(!signal.aborted){
   updateRequest=null;
   $('updateControls').disabled=false;
  }
 }
}

/** @param {string} [token] Present only immediately after creation. */
function renderUploadToken(token){
 $('updateTokenState').textContent=updateData.tokenActive?'已启用':'未启用';
 $('updateIssue').textContent=updateData.tokenActive?'重新生成':'生成令牌';
 $('updateRevoke').disabled=!updateData.tokenActive;
 if(token){
  $('updateSecret').value=token;
  $('updateSecret').hidden=$('updateReveal').hidden=false;
 }
}

/** @param {number} bytes File or disk size. @returns {string} */
function updateSize(bytes){
 if(bytes<1024)return bytes+' B';
 return bytes<1048576?(bytes/1024).toFixed(1)+' KiB':(bytes/1048576).toFixed(1)+' MiB';
}

/** Display the latest reported version per installation in the selected channel.
 * @param {UpdateDashboard['distribution']} rows */
function renderDistribution(rows){
 const total=rows.reduce((sum,row)=>sum+row.devices,0);
 $('updateCount').textContent='· '+total+' 台设备';
 const box=$('updateDistribution');
 box.textContent=total?'按设备最近上报的运行版本统计':'当前渠道暂无设备上报';
 for(const row of rows){
  const line=document.createElement('div'),bar=document.createElement('progress');
  const version='版本 '+row.version+(row.patchVersion?' · 补丁 '+row.patchVersion:'');
  line.className='row';
  bar.setAttribute('aria-label',version);
  bar.max=total;
  bar.value=row.devices;
  line.append(version,bar,row.devices+' 台');
  box.append(line);
 }
}

/** Render a single channel. Storage and the scoped upload token span both channels. */
function renderUpdates(){
 const channel=$('updateChannel').value;
 const enabled=updateData.channels[channel];
 $('updatePin').textContent=enabled?'当前渠道已配置签名证书':'当前渠道未配置签名证书，暂不可上传或发布';
 $('updatePin').classList.toggle('error',!enabled);
 $('updateStorage').textContent='两渠道文件共占用 '+updateSize(updateData.storageBytes);
 $('updateUpload').querySelector('button').disabled=!enabled;
 renderUploadToken();
 renderDistribution((updateData.distribution||[]).filter(row=>row.channel===channel));
 const items=(updateData.items||[]).filter(item=>item.channel===channel);
 $('updateList').textContent=items.length?'':'当前渠道暂无版本，请先上传草稿。';
 for(const item of items)$('updateList').append(updateCard(item,enabled));
 $('updateContent').hidden=false;
}

/** @param {HTMLElement} card Version card. @param {UpdateItem} item Counters by target. */
function renderUpdateStats(card,item){
 const events=item.events||{},rates=card.querySelector('.updateRates');
 const stages=item.patchVersion?[['merge','合成'],['load','加载']]:[['install','安装']];
 for(const [key,label] of [['download','下载'],...stages]){
  const ok=events[key]||0,total=ok+(events[key+'_failed']||0);
  const cell=document.createElement('span'),rate=document.createElement('b');
  rate.textContent=total?(ok*100/total).toLocaleString('zh-CN',{maximumFractionDigits:1})+'%':'—';
  cell.append(label+'成功率',rate,ok+' / '+total+' 次');
  rates.append(cell);
 }
 const failures=card.querySelector('.updateFailures');
 failures.textContent='回滚 '+(events.rollback||0)+' 次 · 最近失败 '+(item.lastFailure||'暂无');
 if(item.patchVersion){
  const total=item.reportingDevices||0,failed=item.failedDevices||0;
  const rate=total?(100*failed/total).toLocaleString('zh-CN',{maximumFractionDigits:1})+'%':'—';
  failures.prepend('安装、合成或启动失败 '+failed+' / '+total+' 台 · '+rate+' · 启动回滚 '+(item.rollbackDevices||0)+' 台（按设备去重） · ');
 }
 for(const [reason,count] of Object.entries(item.failures||{})){
  const row=document.createElement('div');
  row.textContent=reason+' · '+count+' 次';
  failures.append(row);
 }
}

/** Normalize pasted UUID lists and remove duplicates.
 * @param {string} raw @returns {string[]} */
function rolloutIDs(raw){
 return [...new Set(raw.toLowerCase().split(/[\s,，]+/).filter(Boolean))];
}

/** @param {HTMLElement} card @param {UpdateItem} item @param {string} title */
function bindRollout(card,item,title){
 const rollout=card.querySelector('.rollout'),form=rollout.querySelector('form');
 const trial=item.patchVersion>0&&item.status==='draft';
 if(trial){
  form.querySelector('span').textContent='补丁首次试发仅限指定设备，比例 0%。扩大范围需另行确认。';
  form.elements.percent.readOnly=true;
  form.elements.accounts.disabled=form.elements.user.disabled=true;
  form.elements.devices.required=true;
 }
 const action={draft:'发布',paused:'恢复发布',published:'调整灰度'}[item.status];
 rollout.querySelector('summary').textContent=action+' · 当前 '+item.percent+'%';
 form.querySelector('button').textContent='确认'+action;
 const fields=form.elements;
 fields.percent.value=item.percent;
 fields.devices.value=(item.devices||[]).join('\n');
 fields.accounts.value=(item.accounts||[]).join('\n');
 // Reuse account choices already loaded by the console, including after a refresh.
 rollout.ontoggle=()=>{
  const select=fields.user;
  select.length=1;
  if(!rollout.open)return;
  for(const user of financeState?.accounts||[])select.add(new Option(user.email,user.user_id));
  select.disabled=trial||select.length===1;
 };
 fields.user.onchange=()=>{
  fields.accounts.value=rolloutIDs(fields.accounts.value+' '+fields.user.value).join('\n');
  fields.user.value='';
 };
 form.onsubmit=e=>{
  e.preventDefault();
  const percent=fields.percent.valueAsNumber,accounts=rolloutIDs(fields.accounts.value),devices=rolloutIDs(fields.devices.value);
  const scope=percent+'% · 指定 '+accounts.length+' 个账号、'+devices.length+' 台设备';
  const body={percent,accounts,devices};
  if(item.patchVersion){
   if(trial&&!devices.length)return updateNotice('请指定试发设备',true);
   if(item.status==='paused'){
    if(!confirm('已排查失败和回滚报告，确认恢复这份补丁？'))return;
    body.resume=true;
   }
   if(!trial&&(percent>item.percent||devices.some(id=>!(item.devices||[]).includes(id))||accounts.some(id=>!(item.accounts||[]).includes(id)))){
    if(!confirm('确认扩大补丁分发范围？\n'+scope))return;
    body.expand=true;
   }
  }
  if(confirm('确认'+action+' '+title+'？\n'+scope))manageUpdates('/'+item.id+'/publish','POST',body,'已发布 · '+scope);
 };
}

/** Use text nodes for all signed metadata and diagnostic strings.
 * @param {UpdateItem} item @param {boolean} enabled @returns {HTMLElement} */
function updateCard(item,enabled){
 const card=$('updateCard').content.firstElementChild.cloneNode(true);
 const find=selector=>card.querySelector(selector);
 card.dataset.updateId=item.id;
 const mode={silent:'静默',prompt:'提示',force:'强制'}[item.patchMode];
 const title=item.versionName+' ('+item.version+') · '+(item.patchVersion?'补丁 '+item.patchVersion+' · '+mode:'完整 APK · 强制');
 find('h3').textContent=title;
 const badge=find('.updateBadge');
 badge.dataset.status=item.status;
 badge.textContent={draft:'草稿',published:'已发布',paused:'已暂停',withdrawn:'已撤回'}[item.status];
 find('.change').textContent=item.changelog||'暂无更新说明';
 find('.updateMeta').textContent=(item.cleaned?'文件已清理':updateSize(item.size))+' · 更新于 '+new Date(item.updatedAt).toLocaleString('zh-CN');
 find('.updateHash').textContent='基线 ID · '+item.patchBaseId+' ｜ SHA-256 · '+item.sha256;
 renderUpdateStats(card,item);
 const withdrawn=item.status==='withdrawn';
 find('.rollout').hidden=withdrawn||!enabled;
 const label=item.channel+' · '+title;
 if(!withdrawn&&enabled)bindRollout(card,item,label);
 /** @param {string} action @param {boolean} available @param {string} warning @param {string} done */
 function bindAction(action,available,warning,done){
  const button=find('.'+action);
  button.hidden=!available;
  if(available)button.onclick=()=>{
   if(confirm(button.textContent+' '+label+'？\n'+warning))manageUpdates('/'+item.id+'/'+action,'POST',undefined,done);
  };
 }
 bindAction('pause',item.status==='published','暂停新分发，已获取配置的客户端仍可下载。','已暂停分发');
 bindAction('withdraw',!withdrawn,'撤回后无法恢复或复用版本号。已安装的完整 APK 不会降级。','版本已撤回');
 bindAction('cleanup',withdrawn&&!item.cleaned,'永久清理已撤回文件，保留版本记录和撤回配置。','文件已清理');
 return card;
}

$('updateReload').onclick=()=>manageUpdates();
$('updateChannel').onchange=()=>{
 dismissUploadToken();
 $('updateUpload').reset();
 updateNotice('');
 if(updateData)renderUpdates();
 else manageUpdates();
};
$('updateIssue').onclick=()=>{
 if(!updateData.tokenActive||confirm('重新生成会立即吊销旧令牌，是否继续？'))manageUpdates('/token','POST',undefined,'已生成令牌，请立即保存');
};
$('updateRevoke').onclick=()=>{
 if(confirm('吊销后本地构建将无法自动上传草稿，是否继续？'))manageUpdates('/token','DELETE',undefined,'上传令牌已吊销');
};
$('updateDismiss').onclick=dismissUploadToken;
$('updateSecret').onclick=e=>e.target.select();
$('updateTools').ontoggle=()=>{if(!$('updateTools').open)dismissUploadToken()};
$('updateUpload').onsubmit=e=>{
 e.preventDefault();
 const data=new FormData(e.target);
 data.set('channel',$('updateChannel').value);
 manageUpdates('/upload','POST',data,'草稿已上传，请核对版本信息并设置发布范围');
};
window.addEventListener('pagehide',clearUpdates);
window.addEventListener('pageshow',e=>{if(e.persisted&&session&&admin)manageUpdates()});
