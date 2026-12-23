// 4096 personal file links, local navigation and the explicit task-result handoff.
(() => {
  const editor=()=>document.querySelector('[contenteditable="true"][role="textbox"]');
  const modal=()=>document.querySelector('[role="dialog"]:not([aria-hidden=true]),[role="menu"][data-state=open],[role="listbox"]');
  window.codexNewChat=()=>{
    if (modal())return false;
    window.dispatchEvent(new MessageEvent("message",{data:{type:"navigate-to-route",path:"/"}}));
    return true;
  };
  window.codexGoBack=()=>{
    const dialog = document.querySelector("dialog[open]");
    if (dialog) {
      if (typeof dialog.requestClose === "function") dialog.requestClose();
      else if (dialog.dispatchEvent(new Event("cancel",{cancelable:true}))) dialog.close();
      return true;
    }
    if (modal()){
      (document.activeElement||document.body).dispatchEvent(new KeyboardEvent("keydown",{key:"Escape",code:"Escape",bubbles:true,cancelable:true}));
      return true;
    }
    if(window.codexSettingsBack?.())return true;
    if(window.__codexMobile?.closeIfOpen())return true;
    if(location.pathname.startsWith("/thread/"))return window.codexNewChat();
    return false;
  };
  window.codexAppendDraft=(value,target=editor())=>{
    if(!target || modal() || !value)return false;
    target.focus();
    const range=document.createRange();
    range.selectNodeContents(target);
    range.collapse(false);
    const selection=getSelection();
    selection.removeAllRanges();
    selection.addRange(range);
    return document.execCommand("insertText",false,(target.textContent.trim()?"\n\n":"")+value);
  };
  function download(event){
    if(event.type==="keydown" && !["Enter"," "].includes(event.key))return;
    const node=event.target.closest?.("[data-prompt-link-href],a[href]");
    if(!node)return;
    const href=node.getAttribute("data-prompt-link-href")||node.getAttribute("href")||"";
    // URLSearchParams has already decoded a query path. A literal "%20" in a
    // filename must survive export, and a bare percent must never abort a click.
    let path;
    if(href.startsWith("/__dsh/download?") || href.startsWith("/__backend/download?")){
      path=new URL(href,location.origin).searchParams.get("path");
    }else{
      path=href.replace(/^(?:sandbox:|file:\/\/)/,"");
      if(!path.startsWith("/"))return;
      try {path=decodeURIComponent(path)}catch{/* a raw local name may contain % */}
    }
    if(!path?.includes("/sol_workbench/")||!path.startsWith("/"))return;
    event.preventDefault();
    event.stopImmediatePropagation();
    location.href="/__backend/download?path="+encodeURIComponent(path);
  }
  document.addEventListener("click",download,true);
  document.addEventListener("keydown",download,true);

  // Electron's app://fs media scheme is unavailable in WebView. An ordinary
  // img/audio/video request cannot attach the session header either. Retry
  // only those media failures through the same authenticated fetch as uploads.
  const previews = new Map();
  const cleanup = new MutationObserver(records => {
    // Streaming text and inserting rows cannot detach an existing preview.
    // A reused element only invalidates its own request, not every chat image.
    let checkDetached = false;
    for (const record of records) {
      if (record.type === "attributes") {
        const el = record.target, item = previews.get(el);
        if (item && el.getAttribute("src") !== (item.blob || item.src)) release(el);
      } else if (!checkDetached) {
        for (const node of record.removedNodes) {
          if (node.nodeType === 1 && (previews.has(node) || node.childElementCount)) {
            checkDetached = true;
            break;
          }
        }
      }
    }
    if (checkDetached) {
      // A virtualized row can move and reconnect within the same batch.
      for (const el of previews.keys()) if (!el.isConnected) release(el);
    }
  });
  function release(el) {
    const item = previews.get(el);
    if (!item) return;
    previews.delete(el);
    item.controller.abort();
    if (item.blob) URL.revokeObjectURL(item.blob);
    if (!previews.size) cleanup.disconnect();
  }
  window.addEventListener("pagehide", (event) => {
    if (!event.persisted) for (const el of previews.keys()) release(el);
  });
  window.addEventListener("error", async (event) => {
    const el = event.target;
    if (!event.isTrusted || !(el instanceof HTMLImageElement || el instanceof HTMLMediaElement)) return;
    const src = el.getAttribute("src");
    if (!src || !(src.startsWith("app://fs/@fs/") || src.startsWith("/@fs/") ||
        src.startsWith(location.origin + "/@fs/"))) return;
    const url = new URL(src.replace(/^app:\/\/fs\//, "/"), location.origin);
    if (url.origin !== location.origin || !url.pathname.startsWith("/@fs/")) return;
    event.stopImmediatePropagation();
    if (previews.get(el)?.src === src) return;
    release(el);
    if (!previews.size) cleanup.observe(document, {
      subtree: true, childList: true, attributes: true, attributeFilter: ["src"]
    });
    const item = {src, controller: new AbortController(), blob: null};
    previews.set(el, item);
    try {
      const result = await fetch(url.pathname, {
        mode: "same-origin", redirect: "error", signal: item.controller.signal
      });
      if (!result.ok || !/^(image|audio|video)\//i.test(result.headers.get("content-type") || ""))
        throw Error("Unavailable media");
      const data = await result.blob();
      if (previews.get(el) !== item) return;
      if (!el.isConnected || el.getAttribute("src") !== src) return release(el);
      item.blob = URL.createObjectURL(data);
      el.src = item.blob;
    } catch {
      if (previews.get(el) !== item) return;
      release(el);
      // Restore the original renderer's error fallback on denial or decode failure.
      if (el.isConnected && el.getAttribute("src") === src) el.dispatchEvent(new Event("error"));
    }
  }, true);
})();
