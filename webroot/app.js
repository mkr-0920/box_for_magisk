"use strict";
const page = document.getElementById("page");
const state = { route: "overview", back: "overview", status: null, db: null, jobs: [], busy: false, editId: null, detail: null, poll: null, noticeTimer: null, serviceIssue: "", restartRequired: false, connection: null, importDraft: null, logFilter: "", logErrorsOnly: false };
const labels = { clash:"Mihomo / Clash", "sing-box":"sing-box", xray:"Xray", v2fly:"V2Fly", hysteria:"Hysteria" };
const escape = value => String(value ?? "").replace(/[&<>"']/g,c=>({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"}[c]));
const encode = value => btoa(unescape(encodeURIComponent(JSON.stringify(value))));
let serial=0;
function exec(command,timeout) {
  return new Promise((resolve,reject)=>{
    if(!window.ksu || typeof window.ksu.exec!=="function"){reject(new Error("请在 SukiSU Ultra、KernelSU 或 APatch 的模块 UI 中打开。"));return;}
    const callback=`box_manager_${++serial}`;
    const timer=setTimeout(()=>{delete window[callback];reject(new Error("等待后台响应超时，请先刷新状态或查看任务，避免重复提交。"));},timeout);
    window[callback]=(code,stdout)=>{
      clearTimeout(timer);
      delete window[callback];
      let result;
      try{result=JSON.parse(String(stdout).trim());}
      catch{reject(new Error("Box 没有返回有效结果。请刷新状态后再试。"));return;}
      if(Number(code)!==0||result?.ok!==true){
        const failure=new Error(result?.error?.summary||"操作未完成。请刷新确认状态，必要时打开「日志与诊断」。");
        failure.code=result?.error?.code;
        reject(failure);
        return;
      }
      resolve(result.data);
    };
    try{window.ksu.exec(command,"{}",callback);}catch{clearTimeout(timer);delete window[callback];reject(new Error("无法连接模块管理器，请重新打开 Box 页面。"));}
  });
}
async function api(op,input={}) {
  if(!/^[a-z][a-z.-]*$/.test(op))throw new Error("无效操作");
  const encoded=encode(input);
  if(encoded.length<40000){
    const operation=op==="request.finish"?input.operation:op;
    const slow=["service","config.stage","profile.stage","profile.save","backup.restore","subscription.confirm","source.select"].includes(operation);
    return exec(`/data/adb/box/scripts/box.api ${op} '${encoded}'`,slow?300000:65000);
  }
  const request=await api("request.begin");
  try{for(let offset=0;offset<encoded.length;offset+=20000)await api("request.append",{id:request.id,chunk:encoded.slice(offset,offset+20000)});return await api("request.finish",{id:request.id,operation:op});}
  catch(error){try{await api("request.abort",{id:request.id});}catch{}throw error;}
}
function notify(message,error=false){const el=document.getElementById("notice");el.textContent=message;el.classList.toggle("error",error);el.hidden=false;clearTimeout(state.noticeTimer);state.noticeTimer=setTimeout(()=>el.hidden=true,error?12000:6000);}
function toggle(key,value,label){return `<label class="switch"><input type="checkbox" data-toggle="${key}" aria-label="${escape(label)}" ${value?"checked":""} ${state.busy?"disabled":""}><span class="track" aria-hidden="true"></span></label>`;}
function field(name,label,value,type="text"){return `<label class="field"><span>${label}</span><input name="${name}" type="${type}" value="${escape(value)}"></label>`;}
function select(name,label,value,options){return `<label class="field"><span>${label}</span><select name="${name}">${options.map(([id,text])=>`<option value="${id}" ${id===String(value)?"selected":""}>${text}</option>`).join("")}</select></label>`;}
function time(value){return value?new Date(value).toLocaleString("zh-CN",{month:"2-digit",day:"2-digit",hour:"2-digit",minute:"2-digit"}):"尚未更新";}
function title(text,note){return `<h1>${text}</h1><p class="subtitle">${note}</p>`;}
function link(name,note,route){return `<div class="row"><button class="link-row" data-route="${route}"><div><h3>${name}</h3><p class="small">${note}</p></div></button></div>`;}
function noticePending(showActions=true){
  const s=state.status;
  if(!s.pending)return "";
  const entry=state.db?.profiles?.pending?.[s.core];
  const pendingName=entry?.source==="nodes"?"节点订阅集合":state.db?.sources.find(source=>source.id===entry?.source)?.name;
  const discard=entry&&s.module_enabled?'<button class="text-button" data-config-discard>丢弃待应用配置</button>':"";
  const discardActions=discard?`<div class="actions">${discard}</div>`:"";
  if(!s.running){
    const saved=pendingName?`待使用：${escape(pendingName)}`:entry?"新配置已保存":"网络设置已保存";
    return `<div class="banner">${saved}，下次启动服务时应用。${discardActions}</div>`;
  }
  const pendingConfig=pendingName?`待应用：${escape(pendingName)}`:entry?"待应用：本地配置":"";
  const pendingMode=s.applied_mode&&s.applied_mode.toLowerCase()!==s.config.network_mode
    ?`网络模式将切换到 ${escape(s.config.network_mode.toUpperCase())}。`:"";
  if(!s.module_enabled||!s.daemon_running)
    return `<div class="banner">${pendingConfig?`<p>${pendingConfig}</p>`:""}${s.module_enabled?"请先恢复后台，再应用已保存的变更。":"请启用模块后再应用变更。"}${discardActions}</div>`;
  if(s.check_busy)
    return `<div class="banner">${pendingConfig?`<p>${pendingConfig}</p>`:""}请在转发检查完成后应用。${discardActions}</div>`;
  const canReload=s.core==="clash"&&!s.network_pending&&s.healthy&&!state.restartRequired;
  const change=pendingMode||(!canReload?"重启代理后生效。":"");
  return `<div class="banner">${pendingConfig?`<p>${pendingConfig}</p>`:!change?"有新配置待应用。":""}
    ${change?`<p>${change}</p>`:""}
    ${showActions?`<div class="actions">${canReload?'<button data-service="reload">应用配置</button>':'<button data-service="restart">重启并应用</button>'}${discard}</div>`:discardActions}</div>`;
}

function setupStep(s){
  if(s.running||!s.module_enabled||!s.daemon_running)return null;
  if(s.readiness==="missing_core"||s.capabilities.core_installed===false){
    const install=state.jobs.some(j=>j.action==="upkernel"&&j.core===s.core&&j.state==="running");
    const name=s.core==="clash"?"Mihomo":labels[s.core]||s.core;
    return {
      note:install?`正在安装 ${name}。`:`先安装 ${name}，再准备代理配置。`,
      actions:install?'<button class="primary" data-route="tasks">查看安装进度</button>':`<button class="primary" data-maintenance="upkernel">安装 ${escape(name)}</button>`
    };
  }
  if(s.readiness==="missing_config"){
    const supportsSubscription=["clash","sing-box"].includes(s.core);
    return {
      note:supportsSubscription?"添加订阅或导入配置后，才能启动代理。":"导入该内核的配置后，才能启动代理。",
      actions:supportsSubscription?'<button class="primary" data-add>添加订阅</button><button data-route="editor">导入配置</button>':'<button class="primary" data-route="editor">导入配置</button>'
    };
  }
  return {note:"",actions:'<button class="primary" data-service="start">启动代理</button><button data-service="check">验证配置</button>'};
}

function networkSummaryText(ns){
  if(!ns)return "";
  if(ns.is_ctwap){
    if(ns.ctwap_state==="managed"){
      const dns=(ns.ctwap_current?.length?ns.ctwap_current:ns.ctwap_preferred||[]).filter(Boolean).join(", ");
      return `当前网络：ctwap · 系统 DNS 已注入${dns?` (${dns})`:""}`;
    }
    if(ns.ctwap_state==="missing")return "当前网络：ctwap · 系统 DNS 缺失";
    const dns=(ns.ctwap_current||[]).filter(Boolean).join(", ");
    return `当前网络：ctwap · DNS: ${dns||"未知"}`;
  }
  if(ns.type==="wifi")return "当前网络：Wi-Fi";
  if(ns.type==="mobile")return `当前网络：移动网络${ns.extra?` (${ns.extra})`:""}`;
  if(ns.type==="none")return "当前网络：未联网";
  return "";
}

function overview(){
  const s=state.status;
  if(!s)return title("正在读取模块","服务停止时也可管理本地配置。");
  const job=s.jobs.find(j=>["failed","partial"].includes(j.state));
  const offline=s.module_enabled&&!s.daemon_running;
  const available=s.module_enabled&&s.daemon_running;
  const busy=s.running&&s.check_busy;
  const unhealthy=s.running&&!s.healthy&&!busy;
  const warning=unhealthy&&{
    frozen:["内核已冻结","内核已暂停处理流量。请保持管理器在前台，重启服务。"],
    inherited:["内核可能随管理器冻结","切到后台可能导致断网。请在离开管理器前重启服务。"],
    unreadable:["无法检查内核冻结状态","请检查管理器的 root 权限，再重启服务。"]
  }[s.freezer_state];
  const health=warning?warning[0]:busy?"转发检查繁忙":unhealthy?"转发检查未通过":s.running?"代理已启动":"代理已停止";
  const setup=setupStep(s);
  const mode=s.running?s.applied_mode?.toUpperCase()||"无法确认":s.config.network_mode.toUpperCase();
  const ns=s.network_summary;
  const netLine=networkSummaryText(ns);
  const ctwapMissing=s.running&&ns?.is_ctwap&&ns.ctwap_state==="missing";
  const te=s.core_telemetry;
  const coreErrors=s.running&&te?.recent_errors>0;
  return `
    <div class="section-top">
      <h1>概览</h1>
      <span class="status ${offline?"error":available?"ok":""}">${!s.module_enabled?"模块已停用":offline?"后台离线":"后台在线"}</span>
    </div>
    ${offline?`<div class="banner">
      <p>恢复 Box 后台不会启动或重启代理。</p>
      <div class="actions"><button class="primary" data-daemon-start>恢复后台</button></div>
    </div>`:""}
    ${ctwapMissing?`<div class="banner banner-warn">
      <p>当前处于 ctwap 网络且系统 DNS 缺失，可能导致应用无法解析域名。</p>
      <div class="actions"><button class="primary" data-ctwap-quick-apply>立即补回 DNS</button><button class="text-button" data-route="ctwap">查看详情</button></div>
    </div>`:""}
    <div class="group hero">
      <span class="status ${busy?"pending":unhealthy?"error":s.running?"ok":""}">● ${health}</span>
      <strong>${escape(labels[s.core]||s.core)}</strong>
      <p class="small">${escape(s.version)}</p>
      <p class="small">${s.running?"正在使用":"配置模式"}：${escape(mode)}</p>
      ${netLine?`<p class="small">${escape(netLine)}</p>`:""}
      ${s.running&&s.applied_source?`<p class="small inline-line"><span>生效配置：${escape(s.applied_source)}</span><button class="text-button compact-btn" data-route="profiles">切换</button></p>`:""}
      ${s.running&&s.healthy?'<p class="small">转发规则已就绪，尚未测试外网连接。</p>':""}
      ${setup?.note?`<p>${setup.note}</p>`:""}
      ${warning&&available?`<p>${warning[1]}${s.pending?"重启将同时应用已保存的变更。":""}</p>`:""}
      ${busy?'<p>内核仍在运行。防火墙正忙，稍后自动复查。</p>':""}
      ${setup||s.running?`<div class="actions">
        ${setup?.actions||""}
        ${warning&&available?'<button class="primary" data-service="restart">重启服务</button>':""}
        ${s.running?`<button class="${unhealthy&&!warning?"primary":""}" data-route="diagnostics">${unhealthy?"排查连接":"测试连接"}</button>${!(warning&&available)?'<button data-service="restart">重启</button>':""}<button data-service="stop">停止</button>`:""}
      </div>`:""}
    </div>
    ${coreErrors?`<div class="banner banner-warn">
      <p>内核日志发现 ${escape(te.recent_errors)} 条错误${te.last_error?`：${escape(te.last_error)}`:""}</p>
      <div class="actions"><button class="text-button compact-btn" data-open-log="clash.log">查看日志</button></div>
    </div>`:""}
    ${state.serviceIssue?`<div class="banner" role="status">${escape(state.serviceIssue)}</div>`:""}
    ${noticePending(!(warning&&available))}
    <div class="group"><div class="row"><div class="grow"><h3>自动启动代理</h3><p class="small">开机和网络策略启动，保留手动启动能力</p></div>${toggle("auto_start",s.config.auto_start,"自动启动代理")}</div>${link("订阅更新",s.schedule.enabled?`已开启 · 预计 ${time(s.schedule.next_at)}`:"仅手动更新","subscriptions")}${link("节点与连接",s.running?"打开内核面板":"服务启动后可用","dashboard")}</div>
    ${job?`<p class="label">最近需要处理</p><div class="group">${link("任务未完成",escape(jobSummary(job)),"tasks")}</div>`:""}`;
}
function sourceState(source){
  if(!source.enabled&&source.state==="cached")return ["已缓存 · 未启用",""];
  if(!source.enabled)return ["已停用",""];
  if(source.state==="failed")return source.cache_available?["已缓存",""]:["更新失败","error"];
  if(source.state==="applied"&&state.status?.running&&state.status.core===source.core)return ["已生效","ok"];
  if(source.state==="prepared"||source.state==="applied")return ["已准备","pending"];
  if(source.state==="pending")return ["已验证 · 待应用","pending"];
  if(source.state==="cached")return ["已缓存",""];
  return ["待更新",""];
}
function subscriptions(){
  if(!state.db)return title("订阅","正在读取订阅源…");
  const db=state.db,core=state.status.core,selected=db.profiles.active_full[core]||"";
  const canUpdate=db.sources.some(source=>source.enabled&&source.core===core);
  const adding=state.jobs.some(job=>job.core===core&&job.type==="subscription-add"&&job.state==="running");
  const previous=state.jobs.find(job=>job.core===core&&job.type==="subscription-preview"&&job.state==="success"
    &&job.preview?.expires_at>Date.now()&&!db.sources.some(source=>source.id===job.preview.id));
  const canUseNodes=state.status.module_enabled&&core==="clash"&&db.sources.some(
    source=>source.enabled&&source.core===core&&source.kind==="nodes"&&source.cache_available);
  const sources=db.sources.map(source=>{
    const [label,tone]=sourceState(source);
    let domain;
    try{domain=new URL(source.url).host;}catch{domain="地址需要修复";}
    const usage=source.kind==="nodes"?"节点订阅":"完整配置";
    const upcoming=selected===source.id?" · 已选来源":"";
    const canUse=source.kind==="full"&&source.enabled&&source.core===core&&source.cache_available&&state.status.module_enabled;
    return `<div class="source">
      <div class="source-head"><h3>${escape(source.name)}</h3><span class="status ${tone}">${label}</span></div>
      <p class="small">${usage} · ${escape(labels[source.core]||source.core)}${upcoming}</p>
      <p class="domain">${escape(domain)}</p>
      ${(source.update_failed||source.state==="failed")&&source.enabled?`<p class="small error">最近更新失败：${escape(source.summary||"请检查网络或订阅地址。")}${canUse?" 仍可使用缓存。":""}</p>`:""}
      <div class="source-foot"><span class="small">最近成功 ${time(source.last_success)}</span>
        <div class="inline">${canUse?`<button data-use-source="${escape(source.id)}">使用缓存</button>`:""}<button class="text-button" data-edit="${escape(source.id)}">编辑</button><button data-update="${escape(source.id)}" data-core="${escape(source.core)}" ${!source.enabled?"disabled":""}>更新</button></div>
      </div>
    </div>`;
  }).join("");
  return title("订阅","更新用于下载；使用缓存不需要重新下载。")+`
    ${adding?'<div class="banner" role="status">正在添加订阅，下载和校验通过后会出现在这里。</div>':""}
    ${previous?`<div class="group row"><span class="grow">有一份之前下载成功的订阅尚未保存。</span><button data-save-downloaded="${escape(previous.preview.id)}">添加到列表</button></div>`:""}
    <div class="section-top"><span class="small">${db.sources.length} 个订阅源</span><button class="${sources?"text-button":"primary"}" data-add>添加订阅</button></div>
    <div class="group">${sources||'<div class="empty">还没有订阅。添加链接后，下载和校验成功就会出现在这里。</div>'}</div>
    ${canUpdate?`<button class="block" data-update="all" data-core="${escape(core)}">更新启用的订阅</button>`:""}
    ${canUseNodes?`<p class="label">节点订阅集合</p><div class="group row">
      <div class="grow"><p>使用已启用的缓存节点</p><p class="small">保留本地规则</p></div><button data-use-source="">使用节点集合</button>
    </div>`:""}
    <p class="label">更新策略</p><div class="group"><div class="row"><div class="grow"><h3>自动更新</h3>
      <p class="small">${db.schedule.enabled?`预计 ${time(db.schedule.next_at)} · 代理停止时也更新`:"已关闭，仍可立即更新"}</p>
    </div>${toggle("schedule",db.schedule.enabled,"自动更新订阅")}</div>
    ${link("计划与应用方式",`计划 ${escape(db.schedule.cron)} · ${db.schedule.auto_apply?"运行时自动应用":"手动应用"}`,"schedule")}</div>`;
}
function subscriptionImport(){
  const draft=state.importDraft;
  const job=draft?.job;
  if(job?.state==="running")
    return title("正在添加订阅","完成后会自动出现在订阅列表，离开本页也会继续。")+
      `<div class="group row"><p role="status">${escape(jobSummary(job))}</p></div><button data-route="subscriptions">返回订阅</button>`;
  const needsKind=job?.error_code==="SUBSCRIPTION_TYPE_REQUIRED";
  const failed=job&&["failed","partial","cancelled"].includes(job.state);
  if(!["clash","sing-box"].includes(state.status.core))
    return title("添加订阅","这个内核请使用配置文件。")+'<button class="primary" data-route="editor">导入配置</button>';
  return title("添加订阅","下载并校验成功后添加到列表，不会切换当前代理配置。")+`
    <form id="subscription-add-form">
      <label class="field"><span>订阅链接</span><textarea name="url" spellcheck="false" placeholder="https://…">${escape(draft?.url||"")}</textarea></label>
      <label class="field"><span>订阅名称（选填）</span><input name="name" maxlength="80" placeholder="留空自动识别" value="${escape(draft?.name||"")}"></label>
      ${failed?`<p class="error" role="alert">${escape(jobSummary(job))}</p>`:""}
      ${needsKind?select("kind","订阅类型",draft?.kind||"",[["","请选择"],["full","完整配置"],["nodes","仅节点"]]):""}
      <div class="actions"><button type="submit" class="primary">${failed?"重新添加":"添加并下载"}</button></div>
    </form>`;
}
function sourceEditor(){const source=state.db.sources.find(s=>s.id===state.editId);return title(source?"编辑订阅":"添加订阅","保存不会下载、应用或启动代理")+`<form id="source-form">${field("name","名称",source?.name||"")}<label class="field"><span>订阅地址</span><textarea name="url" spellcheck="false" placeholder="https://example.com/subscription">${escape(source?.url||"")}</textarea></label>${select("core","内核",source?.core||state.status.core,[["clash","Mihomo / Clash"],["sing-box","sing-box"]])}${select("kind","用途",source?.kind||"nodes",[["nodes","节点订阅 · 保留本地规则和模板"],["full","完整配置 · 使用订阅中的配置"]])}<div class="group"><label class="check-row"><input name="enabled" type="checkbox" ${source?.enabled!==false?"checked":""}>启用此订阅</label><label class="check-row"><input name="auto" type="checkbox" ${source?.auto!==false?"checked":""}>参与自动更新</label></div><p class="small">sing-box 仅支持原生完整 JSON 配置。更新会检查格式和内核配置有效性。</p><p id="form-error" class="error" role="alert"></p><div class="actions"><button type="button" class="primary block" data-save="source">保存订阅</button>${source?`<button type="button" class="text-button block error" data-delete="${source.id}">删除订阅</button>`:""}</div></form>`;}
function schedule(){const s=state.db.schedule;return title("自动更新","更新计划独立于代理自动启动")+`<form id="schedule-form"><div class="group"><label class="check-row"><input name="enabled" type="checkbox" ${s.enabled?"checked":""}>启用自动更新</label><label class="check-row"><input name="auto_apply" type="checkbox" ${s.auto_apply?"checked":""}>代理运行时自动应用有效配置</label><label class="check-row"><input name="geo" type="checkbox" ${s.geo?"checked":""}>同时更新 Geo 数据</label></div>${select("preset","频率预设","custom",[["custom","保留 / 自定义当前计划"],["six","每天 00、06、12、18 点"],["daily","每天 06:00"]])}${field("cron","Cron 表达式（分钟 小时 日 月 星期）",s.cron)}<p class="small">按照手机时区执行；休眠或断网时可能延迟，失败最多重试两次。</p><p class="label">参与自动更新的订阅</p><div class="group">${state.db.sources.map(source=>`<label class="check-row"><input name="source-${source.id}" type="checkbox" ${source.auto?"checked":""}>${escape(source.name)}</label>`).join("")||'<div class="empty">请先添加订阅</div>'}</div><div class="banner">代理停止时只下载、校验并保存待应用配置。不会启动代理或安装转发规则。</div><button type="button" class="primary block" data-save="schedule">保存更新计划</button></form>`;}
function network(){const c=state.status.config;return title("网络","代理范围与网络切换行为")+`<div class="group">${link("代理模式与端口",`${escape(c.network_mode.toUpperCase())} · IPv6 ${c.ipv6?"开启":"关闭"}`,"network-options")}${link("应用代理","所有应用代理 / 仅选中应用代理","applications")}${link("Wi-Fi 与移动网络",c.auto_start?"按照网络策略启动和停止":"自动启动已关闭，网络不会拉起代理","wifi")}${link("热点、接口与 GID","高级过滤列表","filters")}</div><p class="label">诊断</p><div class="group">${link("ctwap DNS","手动设置系统 DNS，丢失时自动补回","ctwap")}${link("网络与服务诊断","查看路由、服务与调度状态","diagnostics")}</div><p class="small">网络设置保存后显示待应用，使用手动重启让内核和转发规则一起生效。</p>`;}
function networkOptions(){const c=state.status.config,modes=state.status.core==="xray"||state.status.core==="v2fly"?["tproxy"]:state.status.core==="hysteria"?["redirect","tproxy","enhance"]:["redirect","tproxy","mixed","enhance","tun"];return title("代理模式与端口","保存不改变当前运行状态")+`<form id="network-form">${select("network_mode","代理模式",c.network_mode,modes.map(m=>[m,{redirect:"Redirect · TCP 代理、UDP 直连",tproxy:"TProxy · TCP 与 UDP",mixed:"混合 · TCP 重定向、UDP TUN",enhance:"增强 · TCP 重定向、UDP TProxy",tun:"TUN · TCP 与 UDP"}[m]]))}${field("tproxy_port","TProxy 端口",c.tproxy_port||9898,"number")}${field("redir_port","重定向端口",c.redir_port||9797,"number")}<div class="group"><label class="check-row"><input name="ipv6" type="checkbox" ${c.ipv6?"checked":""}>启用 IPv6</label></div><button type="button" class="primary block" data-save="network">保存网络设置</button></form>`;}
function wifi(){const c=state.status.config;return title("网络切换策略",c.auto_start?"控制不同网络下的代理行为":"自启已关闭：网络不会自动启动代理")+`<form id="wifi-form"><div class="group">${[["enable_network_service_control","启用网络策略"],["use_module_on_wifi_disconnect","Wi-Fi 断开时允许启动"],["use_module_on_ctwap_only","仅在 ctwap 移动网络下自动启动（切回 ctnet 等自动停止）"],["use_module_on_wifi","连接 Wi-Fi 时允许启动"],["use_ssid_matching","启用 SSID 匹配"]].map(([key,text])=>`<label class="check-row"><input name="${key}" type="checkbox" ${c[key]?"checked":""}>${text}</label>`).join("")}</div>${select("use_wifi_list_mode","SSID 匹配方式",c.use_wifi_list_mode,[["blacklist","排除列表中的 Wi-Fi"],["whitelist","仅允许列表中的 Wi-Fi"]])}<label class="field"><span>SSID 列表，每行一个</span><textarea name="wifi_ssids_list">${escape(c.wifi_ssids_list.join("\n"))}</textarea></label><p class="small">网络停止策略也会影响手动启动的服务。</p><button type="button" class="primary block" data-save="wifi">保存网络策略</button></form>`;}
const taskActions={"ctwap-check":"ctwap DNS 检查",upkernel:"内核更新","kernel-rollback":"内核回退",geox:"Geo 数据更新",upxui:"内核面板更新",upyq:"安装 yq",upcurl:"安装 curl"};
const taskStages={queued:"等待执行",download:"正在获取数据",validate:"正在检查配置",generate:"正在生成配置",apply:"正在应用配置"};
function jobSummary(job){
  if(job.summary)return job.summary;
  if(job.state==="running")return taskStages[job.stage]||"正在处理";
  if(job.state==="cancelled")return "任务已取消。";
  if(job.state==="partial")return "部分订阅未更新，可查看各订阅的结果。";
  if(job.state==="failed")return job.type==="subscription"?"更新未完成。请检查网络或订阅地址。":"维护未完成，可在「日志与诊断」查看详情。";
  return "任务已完成。";
}
function tasks(){
  const installed=!state.status.running&&state.status.readiness==="missing_config"
    &&state.jobs.some(job=>job.core===state.status.core&&job.action==="upkernel"&&job.state==="success");
  const rows=state.jobs.map(job=>{
    const name=job.type==="subscription"?"订阅更新":["subscription-preview","subscription-add"].includes(job.type)?"添加订阅":taskActions[job.action]||"模块维护";
    const legacy=job.type==="subscription-preview"&&job.state==="success"&&job.preview&&!state.db.sources.some(source=>source.id===job.preview.id);
    const status=legacy?"未保存":{running:"执行中",success:"完成",partial:"部分成功",failed:"失败",cancelled:"已取消"}[job.state]||"状态未知";
    const canCancel=job.state==="running"&&["queued","download"].includes(job.stage);
    const canRetry=job.type==="subscription"&&["failed","partial"].includes(job.state);
    const results=Array.isArray(job.results)?job.results:[];
    return `<div class="row">
      <div class="grow"><h3>${name} · ${escape(labels[job.core])}</h3><p>${escape(legacy?"下载及校验成功，但尚未添加到订阅列表。":jobSummary(job))}</p><p class="small">${time(job.created)}</p></div>
      <span class="status ${job.state==="success"?"ok":["failed","partial"].includes(job.state)?"error":"pending"}">${status}</span>
    </div>
    ${results.length?'<details><summary>各订阅的结果</summary>'+results.map(result=>`<p class="small ${result.ok?"":"error"}">${escape(result.name)}：${result.ok?"验证通过":escape(result.summary||"未更新，请检查订阅地址或格式。")}</p>`).join("")+'</details>':""}
    ${canRetry||canCancel?`<div class="row">${canCancel?`<button data-cancel="${job.id}">取消任务</button>`:`<button data-update="all" data-core="${job.core}">重试订阅更新</button>`}</div>`:""}
    ${legacy&&job.preview.expires_at>Date.now()?`<div class="row"><button data-save-downloaded="${escape(job.preview.id)}">添加到列表</button></div>`:""}`;
  }).join("");
  return title("任务","查看更新和配置应用结果")
    +(installed?'<div class="banner">内核已安装，接下来准备代理配置。<div class="actions"><button class="primary" data-route="overview">继续设置</button></div></div>':"")
    +`<div class="group">${rows||'<div class="empty">还没有任务。手动或定时更新后会显示记录。</div>'}</div>`;
}
function settings(){return title("设置","内核、配置与模块维护")+`<p class="label">内核与配置</p><div class="group">${link("代理内核",escape(state.status.version),"kernel")}${link("配置档案","保存、切换与删除已验证配置","profiles")}${link("当前配置","导入、编辑和验证配置","editor")}${link("更新内核面板","节点和连接面板","panel")}</div><p class="label">数据与排障</p><div class="group">${link("Geo 数据更新","手动更新与独立计划","geo")}${link("备份与恢复","设置、订阅、配置及过滤列表","backup")}${link("日志与诊断","排查连接和操作失败","logs")}${link("依赖工具","查看 yq 和 curl 的安装与版本","dependencies")}</div><p class="label">高级设置</p><div class="group">${link("启动联动与资源限制","管理器联动、IPv6、CPU 与内存","advanced")}</div>`;}
function kernel(){const c=state.status.core;return title("代理内核","切换内核前先停止服务")+`<div class="group"><div class="row"><div class="grow"><h3>${escape(labels[c])}</h3><p class="small">${escape(state.status.version)}</p></div></div></div><form id="kernel-form">${select("bin_name","选择内核",c,Object.entries(labels))}<button type="button" class="primary block" data-save="kernel" ${state.status.running?"disabled":""}>保存内核选择</button></form><div class="actions"><button data-maintenance="upkernel">更新当前内核</button><button data-maintenance="kernel-rollback">恢复升级前内核</button><button data-service="check">校验配置</button></div><p class="small">内核更新可能重启正在运行的代理。请先停止服务再更新，以便保留明确的运行状态。</p>`;}
function editor(){
  const s=state.status;
  const detail=state.detail;
  return title("当前配置",detail?.exists?"保存时先验证，不会立即切换运行中的代理。":"还没有当前配置，导入或输入一份配置即可。")+`
    ${detail?.exists?`<div class="group row">
      <p class="small grow">${s.running?"停止代理后才能删除当前配置。":"仅删除当前配置，不影响订阅、已保存档案或待应用配置。"}</p>
      <button class="text-button error" data-config-delete ${s.running?"disabled":""}>删除当前配置</button>
    </div>`:""}
    <form id="editor-form">
      <label class="field"><span>${escape(labels[s.core])} 配置内容</span>
        <textarea name="content" class="editor" spellcheck="false">${escape(detail?.content||"")}</textarea>
      </label>
      <label class="field"><span>导入本地配置文件</span><input type="file" id="config-file" accept=".json,.yaml,.yml,.txt"></label>
      ${s.core==="hysteria"?'<p class="small">Hysteria 暂无可靠离线校验入口；配置校验失败时不会覆盖原文件。</p>':""}
      <button type="button" class="primary block" data-save="editor">验证并保存待应用配置</button>
    </form>
    <div class="actions"><button data-save-profile>另存为配置档案</button></div>`;
}
function profiles(){return title("配置档案","档案校验通过后保存，使用时生成待应用配置")+`<button class="primary block" data-route="editor">从当前配置创建档案</button><p class="label">已保存档案</p><div class="group">${(state.detail?.profiles||[]).map(p=>`<div class="row"><div class="grow"><h3>${escape(p.name)}</h3><p class="small">${escape(labels[p.core])} · ${time(p.created)}</p></div><button data-profile="${p.id}">使用</button><button class="text-button" data-profile-delete="${p.id}">删除</button></div>`).join("")||'<div class="empty">还没有配置档案</div>'}</div>`;}
function advanced(){const c=state.status.config;return title("高级设置","保存资源设置后手动重启应用")+`<form id="advanced-form"><div class="group">${[["manager_service_control","启用模块时联动启动"],["inotify_log_enabled","记录网络切换日志"],["cgroup_memcg","启用内存限制"],["cgroup_cpuset","启用 CPU 限制"],["cgroup_blkio","启用 I/O 权重"]].map(([key,text])=>`<label class="check-row"><input name="${key}" type="checkbox" ${c[key]?"checked":""}>${text}</label>`).join("")}</div>${field("memcg_limit","内存上限，如 100M",c.memcg_limit||"100M")}${field("allow_cpu","CPU 列表，如 0-7",c.allow_cpu||"0-7")}${field("weight","I/O 权重 10–1000",c.weight||"")}<button type="button" class="primary block" data-save="advanced">保存高级设置</button></form>`;}
function applications(){
  const {filters,apps}=state.detail;
  const lines=(filters.packages||"mode:blacklist").split("\n");
  const mode=lines.find(line=>line.startsWith("mode:"))?.split(":")[1]||"blacklist";
  const selected=lines.filter(line=>line.trim()&&!line.startsWith("#")&&!line.startsWith("mode:"));
  const isSelected=app=>selected.includes(app.key)||(app.user===0&&selected.includes(app.name));
  const sortedApps=[...apps].sort((a,b)=>{
    const sa=isSelected(a)?0:1,sb=isSelected(b)?0:1;
    if(sa!==sb)return sa-sb;
    return a.name.localeCompare(b.name)||a.user-b.user;
  });
  const checkedCount=sortedApps.filter(isSelected).length;
  const applyWhen=state.status.running?"重启代理":"下次启动";
  const guide=state.status.network_pending
    ?`下方是已保存的范围，${applyWhen}后才生效。`
    :`选择要代理或直连的应用；保存的改动在${applyWhen}后生效。`;
  return title("应用代理","按包名及 Android 用户选择代理范围")+`
    <div class="banner">${guide}</div>
    <form id="applications-form">
      ${select("mode","代理范围",mode,[["blacklist","所有应用代理，选中应用直连"],["whitelist","仅选中应用代理"]])}
      <div class="app-filter-bar">
        <input name="search" type="search" placeholder="查找应用包名…">
        <div class="app-filter-meta">
          <label class="inline-check"><input type="checkbox" data-app-selected-only><span>仅看已选</span></label>
          <span class="badge" id="app-selected-count">已选 ${checkedCount} 个</span>
        </div>
      </div>
      <div class="group" id="app-list">${sortedApps.map(app=>`<label class="check-row" data-package="${escape(app.key)}">
        <input name="package" type="checkbox" value="${escape(app.key)}" ${isSelected(app)?"checked":""}>
        <div class="grow"><p>${escape(app.name)}</p><p class="small">Android 用户 ${app.user}</p></div>
      </label>`).join("")||'<div class="empty">应用枚举失败，可在下方填写包名。</div>'}</div>
      <label class="field"><span>补充包名，每行一个（可带用户 ID）</span><textarea name="extra">${escape(selected.filter(key=>!apps.some(app=>app.key===key||(app.user===0&&app.name===key))).join("\n"))}</textarea></label>
      <button type="button" class="primary block" data-save="applications">保存应用范围</button>
    </form>`;
}
function filters(){const data=state.detail||{};return title("高级过滤列表","接口和 GID 设置需手动重启应用")+`<form id="filters-form">${select("kind","编辑列表","interfaces",[["interfaces","热点与网络接口"],["gids","进程 GID"],["packages","应用包名与代理范围"]])}<label class="field"><span>配置内容</span><textarea class="editor" name="text">${escape(data.interfaces||"")}</textarea></label><p class="small">接口：allow wlan+ 或 ignore wlan+；GID：每行一个数字。</p><button type="button" class="primary block" data-save="filters">保存过滤列表</button></form>`;}
function backupView(){return title("备份与恢复","备份包含完整订阅地址，请妥善保存")+`<div class="group"><div class="row"><div class="grow"><h3>导出完整设置备份</h3><p class="small">设置、订阅、当前配置及过滤列表</p></div></div></div><button class="primary block" data-export="backup">导出备份</button><label class="field"><span>选择备份文件</span><input type="file" id="backup-file" accept=".json"></label><div id="restore-preview"></div><p class="small">恢复前必须停止代理。订阅缓存不会随备份恢复，需要重新更新。</p>`;}
const logFiles=[["runs.log","服务日志"],["manager-error.log","最近操作失败"],["maintenance","最近维护记录"],["daemon/daemon.log","后台日志"],["clash.log","Mihomo / Clash 日志"],["sing-box.log","sing-box 日志"],["box_service.log","开机日志"],["netswitch.log","网络切换"],["ctwap-dns.log","ctwap DNS"]];
const logErrorPattern=/error|warn|fail|unhealthy|skip/i;
function getFilteredLogText(text){
  const raw=String(text||"");
  if(!raw)return "暂无日志";
  const keyword=(state.logFilter||"").trim().toLowerCase();
  const errorsOnly=Boolean(state.logErrorsOnly);
  if(!keyword&&!errorsOnly)return raw;
  const lines=raw.split("\n").filter(line=>{
    if(errorsOnly&&!logErrorPattern.test(line))return false;
    if(keyword&&!line.toLowerCase().includes(keyword))return false;
    return true;
  });
  return lines.length?lines.join("\n"):"没有匹配的日志行";
}
function scrollLogToBottom(){
  const pre=document.getElementById("log-text");
  if(!pre)return;
  pre.scrollTop=pre.scrollHeight;
}
function updateLogOutput(scrollBottom=false){
  const pre=document.getElementById("log-text");
  if(!pre||!state.detail)return;
  pre.textContent=getFilteredLogText(state.detail.text);
  if(scrollBottom)scrollLogToBottom();
}
async function copyText(text){
  if(navigator.clipboard&&typeof navigator.clipboard.writeText==="function"){
    try{await navigator.clipboard.writeText(text);return;}catch{}
  }
  const ta=document.createElement("textarea");
  ta.value=text;
  ta.setAttribute("readonly","");
  ta.style.cssText="position:fixed;left:-9999px;top:0;opacity:0";
  document.body.append(ta);
  ta.select();
  const ok=document.execCommand("copy");
  ta.remove();
  if(!ok)throw new Error("当前环境不支持复制");
}
function filterApplications(){
  const form=page.querySelector("#applications-form");
  if(!form)return;
  const query=(form.elements.search?.value||"").trim().toLowerCase();
  const selectedOnly=Boolean(form.querySelector("[data-app-selected-only]")?.checked);
  let checkedCount=0;
  form.querySelectorAll("[data-package]").forEach(row=>{
    const checked=Boolean(row.querySelector('input[name="package"]')?.checked);
    if(checked)checkedCount++;
    const matchesQuery=!query||row.dataset.package.toLowerCase().includes(query);
    const matchesSelected=!selectedOnly||checked;
    row.hidden=!(matchesQuery&&matchesSelected);
  });
  const badge=document.getElementById("app-selected-count");
  if(badge)badge.textContent=`已选 ${checkedCount} 个`;
}
function logs(){
  const selectedName=state.detail?.name||"runs.log";
  const isMaintenance=selectedName==="maintenance";
  return title("日志与诊断","排障时再查看技术细节。分享前请检查是否包含设备或网络信息。")+`
    <div class="group row"><button class="link-row" data-route="diagnostics"><div><h3>检查网络状态</h3><p class="small">后台、代理与流量转发</p></div></button></div>
    ${select("log-name","日志类型",selectedName,logFiles)}
    <button data-read-log>查看所选日志</button>
    ${state.detail?`<div id="log-viewer">
      <div class="log-toolbar">
        <input type="search" data-log-filter placeholder="按关键字过滤日志…" value="${escape(state.logFilter||"")}">
        <div class="log-toolbar-actions">
          <label class="inline-check"><input type="checkbox" data-log-errors-only ${state.logErrorsOnly?"checked":""}><span>仅看错误/警告</span></label>
          <div class="btn-group">
            <button type="button" class="compact-btn" data-copy-log>复制</button>
            <button type="button" class="compact-btn" data-scroll-log-bottom>滚到底部</button>
            <button type="button" class="compact-btn text-button error" data-clear-log ${isMaintenance?"disabled":""}>清空</button>
          </div>
        </div>
      </div>
      <div class="group row log-output"><pre class="grow" id="log-text">${escape(getFilteredLogText(state.detail.text))}</pre></div>
    </div>`:""}`;
}
function connectionReport(result){
  const findings=(result.domestic||result.overseas)
    ?[["forwarding","转发规则"],["dns","系统 DNS"],["domestic","国内连通"],["overseas","海外连通"]]
    :[["forwarding","转发规则"],["dns","系统 DNS"],["connection","测试连接"]];
  const rows=findings.map(([key,label])=>{
    const item=result[key]||{};
    const status={ok:"通过",failed:"未通过",unknown:"未确认",skipped:"未测试"}[item.state]||"未确认";
    return `<div class="row"><div class="grow"><h3>${label}</h3><p class="small">${escape(item.summary)}</p></div>
      <span class="status ${item.state==="ok"?"ok":item.state==="failed"?"error":""}">${status}</span></div>`;
  }).join("");
  const isCtwap=Boolean(state.detail?.network_summary?.is_ctwap??state.status?.network_summary?.is_ctwap);
  const hints=[];
  const actions=[];
  if(result.forwarding?.state==="failed"){
    actions.push('<button class="primary" data-service="restart">重启服务</button>');
  }
  if(result.dns?.state==="failed"&&isCtwap){
    actions.push('<button class="primary" data-route="ctwap">前往修复 ctwap DNS</button>');
  }
  if(result.domestic?.state==="ok"&&result.overseas?.state==="failed"){
    hints.push("本机与国内分流正常，海外出口节点可能失效或延迟过高");
    actions.push('<button class="primary" data-route="dashboard">打开内核面板切换节点</button>');
  }
  const guide=(hints.length||actions.length)
    ?`<div class="banner diag-guide">${hints.map(h=>`<p>${escape(h)}</p>`).join("")}${actions.length?`<div class="actions">${actions.join("")}</div>`:""}</div>`
    :"";
  return `<div class="group">${rows}</div>${guide}`;
}
function diagnosticsView(){
  const d=state.detail||{};
  const network=!d.running?"代理停止时不检查":d.check_busy?"防火墙繁忙，等待复查":d.healthy?"检查通过":"检查未通过";
  const te=d.core_telemetry||state.status?.core_telemetry;
  const hasConns=typeof te?.connections==="number"&&te.connections>=0;
  const recentErrors=typeof te?.recent_errors==="number"?te.recent_errors:0;
  return title("网络诊断","分别检查转发规则、系统 DNS、国内直连与海外代理连通性。")+`
    <div class="test-panel">
      <p class="small">测试由 Box 进程并发探测多个国内与海外高可用站点，分别检查转发、系统 DNS、国内直连与海外代理连通性，不上传配置或订阅。结果不代表其他应用一定经过代理。</p>
      <div class="actions"><button class="primary" data-connection-test ${state.status.module_enabled&&d.daemon_running?"":"disabled"}>测试连接</button></div>
    </div>
    ${state.connection?connectionReport(state.connection):""}
    <div class="group">
    <div class="row"><span class="grow">Box 后台</span><span>${d.daemon_running?"在线":"离线"}</span></div>
    <div class="row"><span class="grow">代理</span><span>${d.running?"运行中":"已停止"}</span></div>
    <div class="row"><span class="grow">转发规则</span><span>${network}</span></div>
    ${hasConns?`<div class="row"><span class="grow">活跃连接</span><span>${escape(te.connections)}</span></div>`:""}
    ${te?`<div class="row"><div class="grow"><span>内核错误</span>${recentErrors>0&&te.last_error?`<p class="small error">${escape(te.last_error)}</p>`:""}</div>${recentErrors>0?`<button class="text-button compact-btn" data-open-log="clash.log">${escape(recentErrors)} 条 · 查看 clash.log</button>`:'<span class="status ok">0</span>'}</div>`:""}
    <details><summary>查看技术详情</summary><pre>${escape(JSON.stringify(d,null,2))}</pre></details>
  </div><div class="actions"><button data-route="logs">日志与诊断</button><button data-export="diagnostics">导出诊断</button></div>`;
}
function ctwapView(){
  const d=state.detail;
  const status={
    missing:"当前 ctwap 没有系统 DNS",managed:"已由 Box 设置",unmarked:"当前地址来源不明，手动设置将替换上方地址。",existing:"网络已提供 DNS 或无法确认来源，不能覆盖。",
    unavailable:"Android 暂未返回 DNS 状态",no_network:"当前没有联网",not_ctwap:"当前网络不是 ctwap"
  }[d.state]||"暂时无法确认 DNS 状态";
  const reason={
    private_dns:"私人 DNS 已开启或状态不可读，不能立即应用。",
    busy:"防火墙正忙，请稍后重新检查。",
    tun_not_ready:"启动 Mihomo 的纯 TUN 模式后可立即应用。"
  }[d.reason];
  const addresses=d.current.length?d.current.map(address=>`<li>${escape(address)}</li>`).join(""):"";
  const canApply=["ready","applied","apply_failed"].includes(d.reason);
  const action=d.state==="unmarked"?"保存并替换 DNS":"保存并立即设置";
  return title("ctwap DNS","不改变 Mihomo 的上游 DNS。")+`
    <section class="group row"><div class="grow">
      <h2>当前系统 DNS</h2>
      ${addresses?`<ul class="dns-addresses">${addresses}</ul>`:""}
      <p class="small">${status}</p>
      ${reason?`<p class="small">${reason}</p>`:""}
      ${d.feedback?`<p role="status">${escape(d.feedback)}</p>`:""}
    </div><button data-route="ctwap">重新检查</button></section>
    <form id="ctwap-form">
      <h2>手动设置 DNS</h2>
      ${field("primary","首选 DNS（IPv4）",d.preferred[0]||"")}
      ${field("secondary","备用 DNS（可留空）",d.preferred[1]||"")}
      <p class="small">Mihomo 纯 TUN 运行且私人 DNS 关闭时，Box 会自动补回丢失的地址。地址相同也可以重新设置。</p>
      <div class="actions">
        <button type="button" class="primary" data-ctwap-apply ${canApply?"":"disabled"}>${action}</button>
        <button type="button" data-save="ctwap">仅保存</button>
      </div>
    </form>`;
}
function dependencies(){
  const rows=[["yq","upyq","供部分内核配置处理使用；Mihomo 订阅解析已内置。"],["curl","upcurl","用于部分下载与维护操作。"]].map(([name,action,usage])=>{
    const status=state.detail?.[name];
    const pending=state.jobs.some(job=>job.action===action&&job.state==="running");
    const last=state.jobs.find(job=>job.action===action&&job.state!=="running");
    const available=status?.state==="available";
    const installed=available&&status.origin==="box";
    const label=pending?"安装或更新中…":installed?"已安装":available?"系统可用":status?.state==="unusable"?"不可用":status?"未安装":"未检查";
    const button=installed?"更新":available?"安装模块版":status?.bundled?"重新安装":"安装";
    return `<div class="row">
      <div class="grow">
        <h3>${name}</h3>
        <p class="small"><strong class="status ${pending?"pending":available?"ok":""}">${label}</strong>${available&&status.version?` · ${escape(status.version)}`:""}</p>
        <p class="small">${usage}</p>
        ${!pending&&last?.state==="failed"?`<p class="small error">上次安装或更新未成功</p>`:""}
      </div>
      <button data-maintenance="${action}" aria-label="${button} ${name}" ${pending?"disabled":""}>${button}</button>
    </div>`;
  }).join("");
  return title("依赖工具","查看安装状态和版本")+ `<div class="group">${rows}</div>`;
}
function maintenanceView(route){const dict={panel:["内核面板","更新节点与连接面板",[["upxui","更新内核面板"]]],geo:["Geo 数据更新","数据更新不会启动已停止的代理",[["geox","立即更新 Geo 数据"]]]};const [name,note,buttons]=dict[route];return title(name,note)+buttons.map(([action,text])=>`<button class="block" data-maintenance="${action}" style="margin-bottom:12px">${text}</button>`).join("")+(route==="geo"?'<button class="block text-button" data-route="schedule">设置自动更新计划</button>':"");}
function render(){if(!state.status){page.innerHTML=title("模块尚未连接","请在 SukiSU Ultra、KernelSU 或 APatch 的模块 UI 中打开完整模块。");return;}const views={dependencies,"subscription-import":subscriptionImport,ctwap:ctwapView,overview,subscriptions,source:sourceEditor,schedule,network,"network-options":networkOptions,wifi,tasks,settings,kernel,editor,profiles,advanced,applications,filters,backup:backupView,logs};page.innerHTML=views[state.route]?views[state.route]():["panel","geo"].includes(state.route)?maintenanceView(state.route):state.route==="diagnostics"?diagnosticsView():"";if(state.route==="logs"&&state.detail)scrollLogToBottom();document.getElementById("back").hidden=["overview","subscriptions","network","tasks","settings"].includes(state.route);document.querySelectorAll("nav [data-page]").forEach(button=>{const current=button.dataset.page===(document.getElementById("back").hidden?state.route:state.back);if(current)button.setAttribute("aria-current","page");else button.removeAttribute("aria-current");});}
async function reloadData(){const [status,db,jobs]=await Promise.all([api("status"),api("subscriptions"),api("jobs")]);state.status=status;state.db=db;state.jobs=jobs.jobs;syncImportJob(jobs.jobs);}
async function go(route,options={}){document.getElementById("notice").hidden=true;if(route==="dashboard"){if(!state.status.running){notify("请先启动服务");return;}try{const response=await fetch("dashboard.json",{cache:"no-store"});const {url}=await response.json();if(!url||!/^http:\/\/[a-zA-Z0-9.:[\]-]+:[0-9]+\/ui\/$/.test(url))throw new Error("当前内核没有可用面板");location.href=url;}catch(error){notify(error.message,true);}return;}if(["overview","subscriptions","network","tasks","settings"].includes(state.route))state.back=state.route;state.route=route;state.detail=null;if(route==="logs"){state.logFilter="";state.logErrorsOnly=false;}page.innerHTML=title("正在读取…","");try{if(route==="profiles")state.detail=await api("profiles");if(route==="editor")state.detail=await api("config.read");if(route==="filters")state.detail=await api("filter.get");if(route==="applications"){const [filters,apps]=await Promise.all([api("filter.get"),api("apps")]);const list=apps.packages.split("\n").map(line=>{const m=line.match(/^package:(\S+) uid:(\d+)/);if(!m)return null;const user=Math.floor(Number(m[2])/100000);return {name:m[1],user,key:`${user}:${m[1]}`};}).filter(Boolean);state.detail={filters,apps:list};}if(route==="diagnostics")state.detail=await api("diagnostics");if(route==="ctwap")state.detail=await api("ctwap.status");if(route==="dependencies")state.detail=await api("tools.status");if(route==="logs"&&options.logName){const data=await api("logs",{name:options.logName});state.detail={name:options.logName,text:data.text};}render();window.scrollTo(0,0);}catch(error){page.innerHTML=title("读取失败",escape(error.message))+`<button data-route="${route}">重试</button>`;}}
async function perform(task,success){
  if(state.busy)return;
  state.busy=true;
  const controls=Array.from(document.querySelectorAll("button,[data-toggle]")).map(el=>[el,el.disabled]);
  controls.forEach(([el])=>el.disabled=true);
  try{
    const result=await task?.();
    if(state.route!=="ctwap")await reloadData();
    if(state.route==="dependencies")state.detail=await api("tools.status");
    state.busy=false;
    render();
    if(state.route==="ctwap"&&state.detail.feedback)window.scrollTo(0,0);
    if(success)notify(success);
    return result;
  }catch(error){
    notify(error.message,true);
    throw error;
  }finally{
    state.busy=false;
    controls.forEach(([el,disabled])=>{if(el.isConnected)el.disabled=disabled;});
  }
}
function downloadFile(name,data){const blob=new Blob([JSON.stringify(data,null,2)],{type:"application/json"});const url=URL.createObjectURL(blob);const a=document.createElement("a");a.href=url;a.download=name;document.body.append(a);a.click();a.remove();setTimeout(()=>URL.revokeObjectURL(url),10000);}
async function save(kind){const form=page.querySelector("form"),data=new FormData(form);if(kind==="ctwap"){await api("ctwap.save",{primary:data.get("primary"),secondary:data.get("secondary")});state.detail=await api("ctwap.status");state.detail.feedback="已保存，当前系统 DNS 未更改。";}
  else if(kind==="source"){const input={name:String(data.get("name")||""),url:String(data.get("url")||""),core:data.get("core"),kind:data.get("kind"),enabled:form.elements.enabled.checked,auto:form.elements.auto.checked};if(state.editId)input.id=state.editId;await api("source.save",input);state.route="subscriptions";notify("订阅已保存，可点击更新验证。代理状态未改变。");}
  else if(kind==="schedule"){for(const source of state.db.sources){const value=form.elements[`source-${source.id}`]?.checked;if(value!==source.auto)await api("source.save",{...source,auto:value});}await api("schedule.save",{cron:String(data.get("cron")),enabled:form.elements.enabled.checked,auto_apply:form.elements.auto_apply.checked,geo:form.elements.geo.checked});state.route="subscriptions";notify("更新计划已保存，代理状态未改变。");}
  else if(kind==="editor"){await api("config.stage",{core:state.status.core,content:String(data.get("content")||"")});state.route="overview";notify("配置验证通过，已保存为待应用版本。");}
  else if(kind==="applications"){
    const keys=[...data.getAll("package"),...String(data.get("extra")||"").split("\n").map(s=>s.trim()).filter(Boolean)];
    if(data.get("mode")==="whitelist"&&!keys.length)throw new Error("请至少选择一个要代理的应用");
    const text=`mode:${data.get("mode")}\n`+[...new Set(keys)].join("\n");
    await api("filter.save",{kind:"packages",text});
    state.detail.filters.packages=text;
    notify(state.status.running?"范围已保存，重启代理后生效。":"范围已保存，下次启动代理时生效。");
  }
  else if(kind==="filters"){await api("filter.save",{kind:data.get("kind"),text:String(data.get("text")||"")});state.route="network";notify("过滤列表已保存，手动重启后生效。");}
  else{const cfg={};for(const [key,value] of data.entries())if(key!=="search")cfg[key]=String(value);form.querySelectorAll("input[type=checkbox]").forEach(input=>cfg[input.name]=input.checked);if(kind==="wifi")cfg.wifi_ssids_list=String(cfg.wifi_ssids_list||"").split("\n").map(s=>s.trim()).filter(Boolean);await api("config.save",cfg);state.route=kind==="kernel"||kind==="advanced"?"settings":"network";notify("设置已保存；需要时手动重启应用。");}}
document.addEventListener("click",event=>{const button=event.target.closest("button");if(!button||button.disabled||state.busy)return;(async()=>{
  if(state.route==="ctwap"&&(button.id==="refresh"||button.dataset.route==="ctwap")){
    const form=page.querySelector("#ctwap-form");
    if(form){
      const draft=Array.from(form.querySelectorAll("input")).filter(el=>el.value!==el.defaultValue);
      await perform(async()=>{state.detail=await api("ctwap.status");});
      for(const el of draft)page.querySelector("#ctwap-form").elements[el.name].value=el.value;
      return;
    }
  }
  if(button.dataset.openLog){
    await go("logs",{logName:button.dataset.openLog});
    return;
  }
  if(button.hasAttribute("data-ctwap-quick-apply")){
    const ns=state.status?.network_summary;
    if(!ns?.ctwap_network){await go("ctwap");return;}
    const label=button.textContent;
    button.textContent="正在补回…";
    try{
      const result=await perform(()=>api("ctwap.apply",{
        network:ns.ctwap_network,
        primary:ns.ctwap_preferred?.[0]||"223.5.5.5",
        secondary:ns.ctwap_preferred?.[1]||""
      }));
      notify(result?.reason==="applied"?"已补回 ctwap 系统 DNS":"已提交 DNS 设置，请确认当前状态");
    }finally{button.textContent=label;}
    return;
  }
  if(button.dataset.page||button.dataset.route){
    const route=button.dataset.page||button.dataset.route;
    await go(route);
    if(route==="overview")await poll();
    return;
  }
  if(button.id==="back"){await go(state.back);return;}
  if(button.id==="refresh"){
    if(["ctwap","dependencies"].includes(state.route)){await go(state.route);return;}
    await perform(state.route==="diagnostics"?async()=>{state.detail=await api("diagnostics");}:null,"状态已刷新");
    return;
  }
  if(button.hasAttribute("data-daemon-start")){
    button.textContent="正在恢复…";
    try{
      await perform(()=>api("daemon-start"));
      if(!state.status.daemon_running)throw new Error("后台仍未连接，请查看网络与服务诊断。");
      notify("Box 后台已恢复");
    }finally{button.textContent="恢复后台";}
    return;
  }
  if(button.hasAttribute("data-add")){
    state.importDraft=null;
    await go("subscription-import");
    return;
  }
  if(button.dataset.saveDownloaded){
    await perform(async()=>{
      await api("subscription.confirm",{id:button.dataset.saveDownloaded,use_now:false});
      state.route="subscriptions";
    },"订阅已添加，当前代理配置未更改。");
    return;
  }
  if(button.hasAttribute("data-connection-test")){
    button.textContent="正在测试…";
    try{await perform(async()=>{state.connection=await api("connection.test");});}
    finally{button.textContent="测试连接";}
    return;
  }
  if(button.dataset.edit){state.editId=button.dataset.edit;await go("source");return;}
  if(button.hasAttribute("data-ctwap-apply")){
    await perform(async()=>{
      const fields=page.querySelector("#ctwap-form").elements;
      const d=state.detail;
      state.detail=await api("ctwap.apply",{
        network:d.network,primary:fields.primary.value,secondary:fields.secondary.value,
        replace:d.state==="unmarked"?d.current.join(" "):""
      });
      const result={
        applied:"已保存，已确认系统使用上方地址。",
        unconfirmed:"已提交，但还不能确认生效。请重新检查当前系统 DNS。",
        apply_failed:"Android 未接受修改。",
        changed:"网络或 DNS 已改变。请重新检查后再试。",
        existing:"当前网络已有 DNS，未覆盖。",
        busy:"防火墙正忙，稍后重试。",
        tun_not_ready:"TUN 尚未就绪，启动代理后重试。",
        private_dns:"无法确认私人 DNS 已关闭，未应用。"
      }[state.detail.reason]||"当前网络不能应用，请重新检查。";
      const applied=state.detail.reason==="applied";
      state.detail.feedback=applied?result:"地址已保存。"+result;
    });
    return;
  }
  if(button.hasAttribute("data-config-delete")){
    if(!confirm("删除当前配置文件？订阅、已保存档案和待应用配置都会保留。"))return;
    await perform(async()=>{
      const result=await api("config.delete");
      state.detail=await api("config.read");
      notify(result.message||"当前配置已删除。");
    });
    return;
  }
  if(button.hasAttribute("data-config-discard")){
    if(!confirm("丢弃待应用配置？当前配置、订阅和已保存的网络设置不变。"))return;
    await perform(async()=>{
      const result=await api("config.discard");
      state.restartRequired=false;
      state.serviceIssue="";
      notify(result.message||"待应用配置已丢弃。");
    });
    return;
  }
  if(button.dataset.save){await perform(()=>save(button.dataset.save));return;}
  if(button.dataset.delete){if(!confirm("删除这条订阅？当前运行配置会保留，后续更新需重新应用。"))return;await perform(async()=>{await api("source.delete",{id:button.dataset.delete});state.route="subscriptions";},"订阅已删除");return;}
  if(button.hasAttribute("data-use-source")){
    const id=button.dataset.useSource;
    await perform(async()=>{
      await api("source.select",{id,core:state.status.core});
      state.restartRequired=false;
      state.serviceIssue="";
      state.route="overview";
    },state.status.running?"缓存已验证，可在概览应用。":"缓存已验证，下次启动时使用。");
    return;
  }
  if(button.dataset.update){const core=button.dataset.core||state.status.core;await perform(async()=>{const job=await api("update",{id:button.dataset.update,core});state.route="tasks";return job;},"更新任务已提交，关闭页面后仍会继续");return;}
  if(button.dataset.service){
    const action=button.dataset.service;
    if(action==="restart"&&!confirm("重启会应用已保存的网络设置或待应用配置，连接可能短暂中断。现在重启？"))return;
    const label=button.textContent;
    button.textContent=({start:"正在启动…",stop:"正在停止…",restart:"正在重启…",check:"正在验证…",reload:"正在应用…"})[action];
    try{
      const result=await perform(async()=>{
        const reply=await api("service",{action});
        if(action!=="check"){
          state.serviceIssue="";
          state.restartRequired=false;
          state.connection=null;
        }
        if(state.route==="diagnostics")state.detail=await api("diagnostics");
        return reply;
      });
      notify(result.message||"操作完成，请查看当前状态");
    }catch(error){
      if(["start","restart","reload"].includes(action)){
        state.serviceIssue=error.message;
        if(action==="reload"&&error.code==="RESTART_REQUIRED")state.restartRequired=true;
        // A failed operation can change which configuration is active.
        await reloadData();
        render();
      }
      throw error;
    }finally{button.textContent=label;}
    return;
  }
  if(button.dataset.maintenance){if(["upkernel","kernel-rollback"].includes(button.dataset.maintenance)&&state.status.running){notify("请先停止服务再更新内核",true);return;}await perform(async()=>{await api("maintenance",{action:button.dataset.maintenance,core:state.status.core});if(state.route!=="dependencies")state.route="tasks";},"维护任务已提交");return;}
  if(button.dataset.cancel){await perform(()=>api("job.cancel",{id:button.dataset.cancel}),"已请求取消任务");return;}
  if(button.hasAttribute("data-read-log")){
    const name=page.querySelector('[name="log-name"]').value;
    await perform(async()=>{const data=await api("logs",{name});state.detail={name,text:data.text};});
    return;
  }
  if(button.hasAttribute("data-copy-log")){
    const text=document.getElementById("log-text")?.textContent||state.detail?.text||"";
    await copyText(text);
    notify("已复制日志");
    return;
  }
  if(button.hasAttribute("data-scroll-log-bottom")){
    scrollLogToBottom();
    return;
  }
  if(button.hasAttribute("data-clear-log")){
    const name=state.detail?.name||page.querySelector('[name="log-name"]')?.value;
    if(!name||name==="maintenance")return;
    if(!confirm("确认清空当前日志？"))return;
    await perform(async()=>{
      await api("logs.clear",{name});
      const data=await api("logs",{name});
      state.detail={name,text:data.text};
    },"日志已清空");
    return;
  }
  if(button.dataset.export){if(button.dataset.export==="diagnostics"&&!confirm("诊断包含设备与网络信息。导出后请先检查内容，再决定是否分享。"))return;await perform(async()=>{const kind=button.dataset.export;const data=await api(kind==="backup"?"backup.export":"diagnostics");downloadFile(`box-${kind}-${Date.now()}.json`,data);},"导出已生成");return;}
  if(button.hasAttribute("data-save-profile")){const name=prompt("配置档案名称");if(!name)return;const content=page.querySelector('[name="content"]').value;await perform(async()=>{await api("profile.save",{name,content,core:state.status.core});state.detail=await api("profiles");state.route="profiles";},"配置档案已保存");return;}
  if(button.dataset.profile){await perform(async()=>{await api("profile.stage",{id:button.dataset.profile});state.route="overview";},"档案已保存为待应用配置");return;}
  if(button.dataset.profileDelete){if(!confirm("删除这份档案？当前运行配置不会被删除。"))return;await perform(async()=>{await api("profile.delete",{id:button.dataset.profileDelete});state.detail=await api("profiles");},"档案已删除");return;}
  if(button.hasAttribute("data-restore")){if(!state.detail?.backup)return;if(!confirm("恢复将覆盖设置、订阅、当前配置和过滤列表，是否继续？"))return;await perform(()=>api("backup.restore",state.detail.backup),"备份已恢复，服务未启动");}
})().catch(error=>notify(error.message,true));});
document.addEventListener("change",event=>{(async()=>{const input=event.target;if(input.dataset.toggle){
    const value=input.checked,key=input.dataset.toggle;
    try{
      await perform(()=>api(key==="schedule"?"schedule.save":"config.save",key==="schedule"?{enabled:value}:{[key]:value}),"设置已保存，代理状态未改变");
    }catch{
      input.checked=!value;
      // The schedule can be saved even if its background launcher failed.
      if(key==="schedule"){await reloadData();render();}
    }
  }
  else if(input.name==="preset"){const cron=page.querySelector('[name="cron"]');if(input.value==="six")cron.value="0 0,6,12,18 * * *";if(input.value==="daily")cron.value="0 6 * * *";}
  else if(input.name==="core"&&state.route==="source"){const kind=page.querySelector('[name="kind"]');kind.querySelector('[value="nodes"]').disabled=input.value==="sing-box";if(input.value==="sing-box")kind.value="full";}
  else if(input.name==="kind"&&state.route==="filters")page.querySelector('[name="text"]').value=state.detail[input.value]||"";
  else if(input.name==="log-name"){state.detail=null;document.getElementById("log-viewer")?.remove();}
  else if(input.hasAttribute("data-log-errors-only")){state.logErrorsOnly=input.checked;updateLogOutput(false);}
  else if(input.hasAttribute("data-app-selected-only")||(input.name==="package"&&input.form?.id==="applications-form")){filterApplications();}
  else if(input.id==="config-file"){const file=input.files[0];if(file){if(file.size>4*1024*1024)throw new Error("配置文件超过 4 MB");page.querySelector('[name="content"]').value=await file.text();}}
  else if(input.id==="backup-file"){const file=input.files[0];if(file){if(file.size>8*1024*1024)throw new Error("备份文件超过 8 MB");let backup;try{backup=JSON.parse(await file.text());}catch{throw new Error("备份文件无法读取，请选择 Box 导出的 JSON 备份。");}if(backup?.format!=="box-manager-v1")throw new Error("不是 Box 管理器备份");state.detail={backup};document.getElementById("restore-preview").innerHTML=`<div class="banner">将覆盖：${escape(Object.keys(backup.files||{}).join("、"))}</div><button class="primary block" data-restore>确认恢复此备份</button>`;}}
})().catch(error=>notify(error.message,true));});
document.addEventListener("input",event=>{if(event.target.form?.id==="ctwap-form")document.getElementById("notice").hidden=true;if(event.target.name==="search"&&event.target.form?.id==="applications-form")filterApplications();if(event.target.hasAttribute("data-log-filter")){state.logFilter=event.target.value;updateLogOutput(false);}});
document.addEventListener("submit",event=>{
  event.preventDefault();
  if(state.busy)return;
  const form=event.target,values=new FormData(form);
  if(form.id!=="subscription-add-form")return;
  const url=String(values.get("url")||"").trim(),kind=String(values.get("kind")||"");
  if(!url){notify("请粘贴订阅链接。",true);return;}
  if(values.has("kind")&&!kind){notify("请选择订阅类型。",true);return;}
  perform(async()=>{
    const name=String(values.get("name")||"").trim();
    const input={url,name,core:state.status.core};
    if(kind)input.kind=kind;
    const result=await api("subscription.add",input);
    state.importDraft={url,name,kind,job:{id:result.job_id,state:"running",stage:"queued"}};
  }).catch(()=>{});
});
function syncImportJob(jobs){
  const draft=state.importDraft,current=draft?.job;
  const job=current&&jobs.find(item=>item.id===current.id);
  if(!job||JSON.stringify(job)===JSON.stringify(current))return false;
  if(job.state==="success"){
    state.importDraft=null;
    if(state.route==="subscription-import")state.route="subscriptions";
    if(state.route==="subscriptions")notify(jobSummary(job));
  }else draft.job=job;
  return true;
}
let polling=false;
async function poll(force=false){
  if(document.hidden||state.busy||polling||!state.status)return;
  polling=true;
  try{
    const previous=state.status;
    const {jobs}=await api("jobs");
    const changed=JSON.stringify(state.jobs)!==JSON.stringify(jobs);
    if(!changed&&!force&&state.route!=="overview")return;
    const current=await api("status");
    const db=changed?await api("subscriptions"):state.db;
    const tools=state.route==="dependencies"&&(force||changed)?await api("tools.status"):null;
    if(state.busy||previous!==state.status)return;
    const importChanged=syncImportJob(jobs);
    if(tools&&state.route==="dependencies")state.detail=tools;
    const statusChanged=["running","healthy","check_busy","freezer_state","pending","network_pending","module_enabled","daemon_running","core","version","readiness","applied_mode","applied_source"].some(k=>previous[k]!==current[k])
      ||previous.config.network_mode!==current.config.network_mode
      ||previous.config.auto_start!==current.config.auto_start
      ||previous.schedule.enabled!==current.schedule.enabled||previous.schedule.next_at!==current.schedule.next_at
      ||JSON.stringify(previous.network_summary)!==JSON.stringify(current.network_summary)
      ||JSON.stringify(previous.core_telemetry)!==JSON.stringify(current.core_telemetry);
    Object.assign(state,{status:current,jobs,db});
    if((tools&&state.route==="dependencies")||(importChanged&&["subscription-import","subscriptions"].includes(state.route))||(changed&&["tasks","overview","subscriptions"].includes(state.route))||(statusChanged&&state.route==="overview"))render();
  }catch(error){if(force)notify(error.message,true);}
  finally{polling=false;}
}
async function init(){try{await reloadData();render();}catch(error){render();notify(error.message,true);}state.poll=setInterval(poll,5000);}
document.addEventListener("visibilitychange",()=>{if(!document.hidden)poll(true);});
init();
