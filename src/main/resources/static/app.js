'use strict';
const $ = id => document.getElementById(id);
const say = s => $('notice').textContent = s;
const money = n => (n/100).toLocaleString('en-IN',{style:'currency',currency:'INR'});
const base64 = b => btoa(String.fromCharCode(...new Uint8Array(b)));
const names = ['Prerna','Kite Books'];
let db, wallets, active=0, offline=false, busy=false, ready=false, connected=false;

function storage(store, method, ...args) {
  return new Promise((resolve,reject)=>{
    const tx=db.transaction(store,method.startsWith('get')?'readonly':'readwrite');
    const op=tx.objectStore(store)[method](...args);
    tx.oncomplete=()=>resolve(op.result);
    tx.onabort=()=>reject(tx.error);
  });
}
async function createWallet(){
  const pair=await crypto.subtle.generateKey({name:'ECDSA',namedCurve:'P-256'},false,['sign','verify']);
  return {id:crypto.randomUUID(), secret:pair.privateKey,
    key:base64(await crypto.subtle.exportKey('spki',pair.publicKey))};
}
async function sign(w,message){
  return base64(await crypto.subtle.sign({name:'ECDSA',hash:'SHA-256'},w.secret,new TextEncoder().encode(message)));
}
async function request(path,body,headers={}){
  const r=await fetch('/api/'+path,{method:body?'POST':'GET',cache:'no-store',
    headers:{'Content-Type':'application/json',...headers},body:JSON.stringify(body),signal:AbortSignal.timeout(6000)});
  const text=await r.text();
  if(!r.ok){
    const error=new Error(JSON.parse(text||'{}').message||'Request rejected');
    error.permanent=[400,401,403,422].includes(r.status);
    throw error;
  }
  return text?JSON.parse(text):null;
}
function item(box,title,detail,amount,button,action){
  const row=document.createElement('div'), col=document.createElement('div'), sub=document.createElement('div');
  row.className='item'; sub.className='sub';
  col.textContent=title; sub.textContent=detail; col.append(sub); row.append(col);
  const value=document.createElement('strong');
  value.textContent=money(amount); if(amount>0)value.className='plus'; row.append(value);
  if(button){
    const b=document.createElement('button');
    b.textContent=button; b.onclick=()=>action(b); row.append(b);
  }
  $(box).append(row);
}
function nameOf(id){
  return id==='reserve'?'Demo funding':names[wallets.findIndex(w=>w.id===id)]||id.slice(0,8)+'…';
}
async function render(){
  const index=active,w=wallets[index];
  const snapshot=await storage('data','get',w.id);
  const list=(await storage('queue','getAll')).filter(o=>o.payer===w.id).sort((a,b)=>a.created-b.created);
  if(index!==active)return;
  $('network').textContent=offline?'Go online':'Go offline';
  $('sync').textContent=offline?'Offline mode':connected?'● Online':'Last saved';
  $('total').textContent=snapshot?money(snapshot.balance):'₹ —';
  $('address').textContent=w.id;
  $('pending').textContent=money(list.reduce((s,o)=>s+(o.error?0:o.amount),0))+' pending debit';
  $('submit').disabled=!ready;
  $('submit').textContent=offline||!connected?'Sign & queue ↗':'Sign & send ↗';
  $('orders').replaceChildren(); $('history').replaceChildren();
  if(!list.length) $('orders').innerHTML='<p>No pending orders for this wallet.</p>';
  for(const o of list){
    item('orders',nameOf(o.recipient),o.error?'Rejected · '+o.error:'Awaiting settlement · '+o.id.slice(0,8),
      -o.amount,o.error?'Dismiss':null,async()=>{await storage('queue','delete',o.id);await render()});
  }
  for(const p of snapshot?.history||[]){
    const incoming=p.recipient===w.id;
    const refundable=incoming&&p.payer!=='reserve'&&!p.original_id&&!p.refund&&!list.some(o=>o.original===p.id&&!o.error);
    const title=(p.original_id?'Refund · ':'')+nameOf(incoming?p.payer:p.recipient);
    const detail=new Date(p.settled).toLocaleString('en-IN')+' · '+p.id.slice(0,8)+(p.refund?' · Refunded':' · Settled');
    item('history',title,detail,incoming?p.amount:-p.amount,refundable?'Refund':null,async b=>{
      if(confirm('Return '+money(p.amount)+' to '+nameOf(p.payer)+'?')){
        b.disabled=true;
        await enqueue(w,p.payer,p.amount,p.id);
      }
    });
  }
}
async function enqueue(w,recipient,amount,original=null){
  const id=crypto.randomUUID(), created=Date.now(), payer=w.id;
  const message=['relay-v1',id,payer,recipient,amount,created,original||''].join('|');
  const signature=await sign(w,message);
  await storage('queue','add',{id,payer,recipient,amount,created,original,signature},id);
  say('Signed and saved on this device. Awaiting settlement.');
  await render();
  await sync();
}
async function sync(){
  if(busy||offline||!wallets)return;
  busy=true;
  try{
    if(!ready){
      for(const {id,key} of wallets) await request('wallets',{id,key});
      await storage('data','put',true,'registered');
      ready=true;
    }
    const list=(await storage('queue','getAll')).sort((a,b)=>a.created-b.created);
    for(const order of list){
      if(order.error||offline)continue;
      try{
        await request('payments',order);
        await storage('queue','delete',order.id);
      }catch(e){
        if(!e.permanent)throw e;
        await storage('queue','put',{...order,error:e.message},order.id);
      }
    }
    for(const w of wallets){
      const time=Date.now();
      const proof=await sign(w,'read-v1|'+w.id+'|'+time);
      const data=await request('wallets/'+w.id,undefined,{'X-Time':String(time),'X-Proof':proof});
      await storage('data','put',data,w.id);
    }
    connected=true;
    if(!offline)say('Last synced at '+new Date().toLocaleTimeString()+' · Check the device queue for rejected orders.');
  }catch(e){
    connected=false;
    say(ready?'Sync unavailable. Orders stay on this device. '+e.message:'Connect to the server to register both wallets. '+e.message);
  }finally{busy=false;await render()}
}
async function start(){
  if(!crypto.subtle)throw Error('Open on localhost or HTTPS.');
  if('serviceWorker' in navigator) navigator.serviceWorker.register('/sw.js').catch(()=>say('Offline reload unavailable.'));
  db=await new Promise((resolve,reject)=>{
    const req=indexedDB.open('relay-v1',1);
    req.onupgradeneeded=()=>['data','queue'].forEach(n=>req.result.createObjectStore(n));
    req.onsuccess=()=>resolve(req.result);req.onerror=()=>reject(req.error);
  });
  wallets=await storage('data','get','wallets');
  if(!wallets){
    wallets=[await createWallet(),await createWallet()];
    await storage('data','add',wallets,'wallets');
  }
  ready=await storage('data','get','registered');
  $('wallet').value='0';
  $('target').value=wallets[1].id;
  $('wallet').onchange=()=>{active=Number($('wallet').value);$('target').value=wallets[1-active].id;render()};
  $('network').onclick=async()=>{
    offline=!offline;
    if(offline)say('Offline simulation · New payments stay on this device.');
    await render(); await sync();
  };
  $('copy').onclick=async()=>{await navigator.clipboard.writeText(wallets[active].id);say('Wallet ID copied.')};
  $('retry').onclick=()=>offline?say('Go online to settle pending orders.'):sync();
  $('reconcile').onclick=async()=>{
    if(offline)return say('Go online to check the ledger.');
    try{
      const a=await request('audit');
      alert('Ledger audit\nBalance mismatches: '+a.drift+'\nBroken entry pairs: '+a.broken);
    }catch(e){say(e.message)}
  };
  $('send').onsubmit=async event=>{
    event.preventDefault();
    const recipient=$('target').value.trim().toLowerCase(),w=wallets[active];
    const amount=Math.round(Number($('amount').value)*100);
    if(!/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(recipient)||recipient===w.id||amount<=0||amount>100000000)
      return say('Use a different valid wallet ID and ₹0.01 to ₹10,00,000.');
    $('amount').value='';
    try{await enqueue(w,recipient,amount)}catch(e){say('Check the queue before retrying. '+e.message)}
  };
  await render();await sync();
  window.addEventListener('online',sync);
  setInterval(sync,5000);
}
start().catch(e=>say(e.message));
