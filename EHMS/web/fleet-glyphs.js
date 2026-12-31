/* Trusted built-in SVG library: saved values are keys, never SVG or URLs. */
(function(root){
  const defs={
    "silo":["筒仓","M18 17C18 8 46 8 46 17V34L32 49L18 34Z M18 17C18 23 46 23 46 17 M23 40v12m18-12v12 M25 27h14m-14 6h14","M24 34h16"],
    "roof-filter":["仓顶除尘器","M17 21h30v20H17z M22 20v-6h20v6 M23 41v7m18-7v7 M11 27h6m30 0h6","M24 25v11m8-11v11m8-11v11"],
    "air-slide":["空气斜槽","M10 16l44 16v11L10 27z M17 30v15m30-5v9 M8 47h47","M17 21l29 10m-5-6 5 6-7 1"],
    "inlet-filter":["入口除尘器","M14 19h36v19L32 48 14 38z M8 25h6m36 0h7 M20 43v8m24-8v8 M20 16h24","M22 24v10m10-10v15m10-15v10"],
    "elevator":["斗式提升机","M29 8h17v42H24v-9h5z M28 13H15v10h14 M21 50h29 M35 13h5m-5 32h5","M37 16v25m-4-20 4-5 4 5"],
    "fan":["高压离心风机","M33 46a17 17 0 1 1 9-32h13v10H48v8c0 8-7 14-15 14z M15 49h37","M32 22a8 8 0 1 1 0 16a8 8 0 0 1 0-16z m0 8 4-5m-4 5-6-1m6 1 2 6"],
    "tippler":["移动式翻箱机","M13 42h38 M17 42v7m30-7v7 M12 51h40 M21 33l-5 9m27-5 5 5","M18 18l25-9 9 23-25 9z M26 18l5 13m3-16 5 13m2-15 5 13"],
    "hopper":["钢结构卸料斗","M10 14h44L41 37H23Z M25 37h14v8H25z M16 25v25m32-25v25 M12 51h40","M26 22l6 6 6-6m-6 6v5"],
    "unloading-filter":["拆箱系统除尘器","M9 16h46v22l-8 9H17l-8-9z M7 15h50 M14 44v8m36-8v8 M9 35h46","M17 21v10m10-10v10m10-10v10m10-10v10"],
    "compressor":["螺杆空压机","M9 16h46v32H9z M12 50h40 M14 36h36 M14 22h5v8h-5z M47 23h4m-4 4h4m-4 4h4","M28 27a5 5 0 1 1 0 .1m8-.1a5 5 0 1 1 0 .1"],
    "loader":["库底装车机","M18 11h28v10H18z M24 21v17l-6 6h28l-6-6V21 M9 47h46v5H9z","M24 26h16m-16 5h16m-16 5h16 M30 44v2m4-2v2"],
    "container-crane":["集装箱门机","M8 13h48v6H8z M12 19v29h-4m44-29v29h4 M8 51h48 M13 29l8-10m30 10-8-10","M26 28V19m12 9v-9 M22 28h20v12H22z M27 31v6m5-6v6m5-6v6"],
    "gantry":["钢材门式起重机","M7 13h50v7H7z M12 20l5 28m35-28-5 28 M8 48h16m16 0h16 M7 52h50","M26 17h12m-6 3v13c0 5 7 5 7 0"],
    "magnetic-bridge":["磁吸桥式起重机","M7 12h50v8H7z M8 24h48 M12 10v14m40-14v14 M12 48h40 M15 50h34","M32 24v7m-13 0h26 M20 36h7v5h-7z M37 36h7v5h-7z"],
    "coil-bridge":["C型吊具桥式起重机","M7 12h50v8H7z M8 24h48 M12 10v14m40-14v14 M31 41a7 7 0 1 1 14 0a7 7 0 1 1-14 0","M32 24v6h-10v19h20 M34 41h8"],
    "hook-bridge":["吊钩桥式起重机","M7 12h50v8H7z M8 24h48 M12 10v14m40-14v14 M22 20h10v6H22z M41 20h8v6h-8z","M25 26v11a6 6 0 0 0 12 0m7-11v6a4 4 0 0 0 8 0"],
    "truck-scale":["汽车衡","M6 42h52v5H6z M12 47v4m40-4v4","M13 24h23v13H13z M36 29h9l7 6v4H36 M21 38a3 3 0 1 0 0 .1m23-.1a3 3 0 1 0 0 .1"],
    "rail-scale":["轨道衡","M8 43h48v5H8z M10 50h44 M15 48v3m9-3v3m9-3v3m9-3v3m9-3v3","M13 22h38v13H13z M10 35h44m-33 3a3 3 0 1 0 0 .1m23-.1a3 3 0 1 0 0 .1"],
    "generic":["通用设备","M14 18h36v27H14z M9 48h46 M18 45v6m28-6v6","M26 25h12v12H26z M32 18v7m0 12v8 M14 31h12m12 0h12"]
  };
  const codes=Object.fromEntries(["silo","roof-filter","air-slide","inlet-filter","elevator","fan","tippler","hopper","unloading-filter","compressor","loader","container-crane","gantry","magnetic-bridge","coil-bridge","hook-bridge","truck-scale","rail-scale"].map((key,i)=>[(i<12?"P":"S")+String(i<12?i+1:i+2).padStart(2,"0"),key]));
  const byName=[
    [/仓顶.*除尘|仓顶除尘/,"roof-filter"],[/入口.*除尘|斜槽.*除尘/,"inlet-filter"],[/拆箱.*除尘|除尘/,"unloading-filter"],
    [/筒仓/,"silo"],[/斜槽/,"air-slide"],[/提升机/,"elevator"],[/风机/,"fan"],[/翻箱|翻车/,"tippler"],
    [/卸料斗|接料|卸料设备/,"hopper"],[/空压|压缩机/,"compressor"],[/库底装车|散装机/,"loader"],
    [/集装箱.*门|轨道式门机/,"container-crane"],[/磁吸|电磁/,"magnetic-bridge"],[/C\s*[型形].*[吊钩具]/i,"coil-bridge"],
    [/桥式|桥吊|桥机/,"hook-bridge"],[/门式|门吊|门机/,"gantry"],[/汽车衡|地磅/,"truck-scale"],[/轨道衡/,"rail-scale"]
  ];
  function key(device){
    if(Object.hasOwn(defs,device.animationKey))return device.animationKey;
    const id=String(device.code||"").match(/^CAT-([PS]\d{2})-/)?.[1];
    if(Object.hasOwn(codes,id))return codes[id];
    return byName.find(([rx])=>rx.test(device.type||"")||rx.test(device.name||""))?.[1]||"generic";
  }
  function svg(id){
    const glyph=Object.hasOwn(defs,id)?id:"generic";
    const [,body,motion]=defs[glyph];
    return '<svg class="fleet-glyph" data-glyph="'+glyph+'" viewBox="0 0 64 60" aria-hidden="true"><path class="fleet-glyph-body" d="'+body+'"/><path class="fleet-glyph-motion" d="'+motion+'"/></svg>';
  }
  const api={key,svg,options:Object.entries(defs).map(([id,[label]])=>[id,label])};
  if(typeof module!=="undefined")module.exports=api;
  else root.EhmFleetGlyphs=api;
})(globalThis);
