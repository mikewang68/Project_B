// Original equipment schematics. Geometry keys are BOM suffixes, never live status or sensor values.
(function(root){
  'use strict';
  const steel='#9dbacf',light='#d9e8ef',navy='#284764',teal='#26b8b4',gold='#f4b34d';
  const rect=(x,y,w,h,c=steel,r=3)=>`<rect x="${x}" y="${y}" width="${w}" height="${h}" rx="${r}" fill="${c}"/>`;
  const line=(d,c=steel,w=3)=>`<path d="${d}" fill="none" stroke="${c}" stroke-width="${w}" stroke-linejoin="round"/>`;
  const shape=(d,c=steel)=>`<path d="${d}" fill="${c}" stroke="#27445a" stroke-width="2"/>`;
  const dot=(x,y,r,c=steel)=>`<circle cx="${x}" cy="${y}" r="${r}" fill="${c}"/>`;
  const repeat=(n,fn)=>Array.from({length:n},(_,i)=>fn(i)).join('');
  function motor(x,y,w=72,h=42){
    return rect(x-6,y+h-2,w+12,7,steel)+rect(x,y,w,h,teal,7)+repeat(7,i=>rect(x+7+i*(w-16)/7,y+5,3,h-10,'#167b87',1))+rect(x+w-8,y+2,10,h-4,light);
  }
  function body(id){
    let a={},g='';
    const legs=(x,y,w)=>rect(x,y,10,290-y)+rect(x+w-10,y,10,290-y)+line(`M${x+5} ${y}l${w-10} ${290-y}m0 ${y-290}l${10-w} ${290-y}`,navy,5);
    const tank=(x,y,w,h)=>rect(x,y,w,h,'url(#ehmSteel)',8)+repeat(4,i=>rect(x-3,y+14+i*(h-24)/4,w+6,4,navy));
    if(id==='P01'){
      g=legs(190,193,216)+shape('M195 186H401L324 251H272Z',steel)+tank(187,58,222,138)
        +shape('M182 59L257 32H339L414 59Z',light)+rect(268,17,45,18,teal)+rect(354,23,26,21,gold)
        +rect(278,249,40,25,teal)+line('M163 285V45H183V285',steel,4)+repeat(19,i=>line('M163 '+(55+12*i)+'h20',steel,2))
        +line('M421 82h17v115h-17',teal,6)+rect(407,76,21,12,gold)+rect(407,187,21,12,gold);
      a={SILO:[295,125],VENT:[366,33],TOP:[289,25],HIGH:[433,82],LOW:[433,193],CONE:[297,230],WALL:[200,253]};
    }else if(['P02','P04','P09'].includes(id)){
      const n=id==='P09'?5:3, w=280/n;
      g=legs(158,160,284)+line('M66 145H165M399 73H512V31',steel,21)
        +rect(156,50,288,133,navy)+rect(148,45,304,13,teal)+line('M116 36H426',gold,7);
      for(let i=0;i<n;i++){
        const x=160+i*w;
        g+=rect(x,82,w-5,95,steel)+shape(`M${x} 179h${w-4}l${-w/2+9} 53h-14Z`,light)
          +repeat(4,j=>rect(x+4+j*(w-10)/4,89,(w-10)/5,78,navy,3))+line(`M${x+w/2} 35v35`,gold,4);
        if(n===5)a['CELL'+(i+1)]=[x+w/2,149];
      }
      g+=rect(173,230,252,20,teal)+dot(493,72,33,navy)+dot(493,72,24,light)+dot(493,72,12,teal);
      Object.assign(a,{FILTER:[280,99],CLEAN:[122,36],FAN:[494,73],BIN:[301,232],INLET:[94,145],OUT:[540,31]});
    }else if(id==='P03'){
      g=line('M132 124V287M455 185V287',steel,12)+rect(89,42,52,54,teal)
        +shape('M67 78L530 158V231L67 151Z',steel)+shape('M69 124L528 204V228L69 148Z',navy)
        +line('M67 122L530 202',gold,6)+line('M132 228V149M294 258V179M437 274V204',teal,11)
        +rect(486,227,41,49,light)+repeat(7,i=>line(`M${105+60*i} ${86+i*10.4}v69`,navy,2));
      a={FEED:[115,58],PLENUM:[132,190],FABRIC:[271,158],CHUTE:[397,160],OUT:[507,254]};
    }else if(id==='P05'){
      g=rect(231,26,130,256,steel,28)+rect(246,34,100,236,navy,28)+rect(252,42,88,219,teal,38)
        +rect(258,47,76,209,navy,36)+dot(296,72,28,light)+dot(296,231,28,light)
        +repeat(5,i=>rect(232,89+27*i,28,17,gold)+rect(332,89+27*i,28,17,gold))
        +shape('M229 211L151 178V214L229 258Z')+shape('M361 57L436 96V125L361 90Z')
        +rect(180,37,54,47,gold)+motor(94,43)+rect(205,266,185,20,steel);
      a={DRIVE:[126,64],TAIL:[296,230],HEAD:[296,67],GEAR:[205,61],CHAIN:[239,149],BOOT:[189,214],OUT:[410,97]};
    }else if(id==='P06'){
      g=rect(83,270,438,16,steel)+legs(128,184,112)+rect(330,234,154,36,navy)
        +rect(102,50,174,47,steel)+dot(205,167,118,steel)+dot(205,167,100,navy)
        +repeat(12,i=>`<path d="M205 144Q223 109 194 79" fill="none" stroke="#6c9bad" stroke-width="8" transform="rotate(${i*30} 205 167)"/>`)
        +dot(205,167,45,teal)+dot(205,167,29,navy)+rect(222,157,139,19,gold)+motor(336,111,156,119)
        +rect(492,138,25,62,steel);
      a={MOTOR:[413,166],BEARING:[305,168],AIR:[119,66],ROTOR:[204,103],INLET:[197,165],REAR:[504,166]};
    }else if(id==='P07'){
      g=rect(69,246,460,20,steel)+rect(164,196,91,49,teal)+line('M302 239L243 145',light,16)
        +line('M302 239L271 190',gold,25)+repeat(4,i=>dot(106+129*i,274,18,navy)+dot(106+129*i,274,9,steel))
        +'<g transform="rotate(18 437 220)">'+rect(123,111,318,103,teal)+repeat(15,i=>rect(134+i*20,119,7,84,'#127981'))+rect(115,209,338,15,gold)+rect(117,190,25,29,light)+'</g>'
        +dot(437,222,15,steel)+rect(493,254,10,38,gold);
      a={ROTATE:[437,222],CLAMP:[144,110],HYD:[281,209],LIFT:[245,153],CAR:[363,259],PUMP:[198,217],BASE:[502,272]};
    }else if(id==='P08'){
      g=legs(127,75,345)+shape('M112 67H488L345 205H255Z')+rect(99,48,402,27,teal)
        +line('M150 85H450L329 189H271Z',navy,4)+rect(260,204,80,20,gold)+rect(275,224,50,60,light)+motor(371,125,60,36);
      a={HOPPER:[296,114],VIBRATOR:[401,145],GATE:[300,213],FRAME:[128,237],OUT:[300,268]};
    }else if(id==='P10'){
      g=rect(69,67,453,213,navy,7)+rect(80,78,431,189,'#142e41')+motor(100,172,124,71)
        +line('M121 107H298V184H380V108H463V41H528',teal,16)
        +tank(354,105,58,136)+rect(103,91,77,34,light)+rect(249,161,83,76,steel,13)
        +dot(292,193,29,navy)+dot(292,193,13,teal)+rect(438,106,53,139,teal)
        +repeat(12,i=>rect(444,111+11*i,41,5,navy))+line('M380 221V254H291V228',gold,8);
      a={MOTOR:[154,203],AIREND:[290,190],INTAKE:[140,108],SEP:[380,145],OIL:[342,254],COOL:[464,186],EXIT:[497,41]};
    }else if(id==='P11'){
      g=shape('M182 18H418L338 79H262Z')+rect(250,70,100,22,gold)+rect(179,95,242,12,steel)
        +motor(178,54,52,38)+line('M198 107V242H397V107',steel)
        +repeat(9,i=>rect(252+i*2,106+14*i,96-4*i,12,i%2?steel:teal))
        +rect(213,233,174,18,light)+shape('M257 248H343L323 270H277Z',gold)
        +line('M341 208H429V63H474',teal,13)+rect(417,252,96,36,navy)+rect(214,272,173,22,steel);
      a={VALVE:[300,81],LOADER:[300,129],METER:[470,268],WINCH:[200,69],HEAD:[300,250],VENT:[431,109],SLEEVE:[300,191]};
    }else if(['P12','S14','S15','S16','S17'].includes(id)){
      const gantry=['P12','S14'].includes(id), y=gantry?275:105;
      for(const x of [80,520]){
        if(gantry)g+=shape(`M${x-9} 90h18l26 185h-26l-9-109-9 109h-26Z`,steel);
        else g+=rect(x-11,119,22,171,navy)+rect(x-30,120,60,12,steel);
        g+=rect(x-43,y-8,86,19,gold)+dot(x-27,y+10,9,steel)+dot(x+27,y+10,9,steel);
      }
      g+=rect(38,73,524,25,gold)+rect(35,65,530,8,light)+repeat(19,i=>rect(54+27*i,77,3,17,navy))
        +rect(146,99,54,49,steel)+rect(153,108,40,19,navy)+rect(216,49,188,15,teal)
        +motor(222,18,51,27)+rect(287,15,41,32,light)+rect(340,17,33,29,gold)+dot(242,63,10,navy)+dot(386,63,10,navy)
        +rect(271,101,79,26,teal)+line('M280 122L298 183H322L340 122M297 124L305 182M321 182L330 125',steel,3)+rect(290,177,40,19,gold);
      a={'HOIST-MTR':[245,31],'HOIST-GBX':[306,29],'HOIST-BRK':[359,31],DRUM:[310,114],TRAVEL:[494,84],LEFT:[79,y],RIGHT:[521,y],GIRDER:[158,81],BOX:[174,127],TROLLEY:[398,63]};
      if(gantry){g+=line('M80 65V24H101',steel,5)+dot(69,24,7,teal);a.WIND=[94,28];}
      if(id==='P12'){
        g+=rect(190,196,241,13,gold)+rect(192,212,237,73,teal)+repeat(13,i=>rect(202+i*17,216,7,64,'#197984'))+rect(183,192,16,27,light)+rect(422,192,16,27,light);
        a.SPREADER=[311,203];
      }else if(id==='S15'){
        g+=rect(170,201,280,13,gold)+repeat(4,i=>rect(184+i*67,214,30,26,teal)+rect(169+i*67,235,60,8,light))
          +repeat(4,i=>rect(139,245+i*9,342,6,steel))+rect(411,24,48,38,teal);
        a.MAG=[308,205];a.RECT=[435,42];a.COIL=[265,230];
      }else if(id==='S16'){
        g+=dot(321,249,46,steel)+dot(321,249,25,navy)+line('M310 195H256V249H334',gold,15);a['C-HOOK']=[257,230];
      }else{
        g+=line('M310 193v19c-50 32 25 71 30 11l-16 14',gold,12);a.HOOK=[305,233];
      }
    }else if(id==='S18'||id==='S19'){
      g=rect(50,251,495,25,navy)+rect(70,200,455,22,steel)+rect(446,101,13,95,steel)
        +rect(421,71,91,52,teal)+rect(430,79,73,26,navy)
        +repeat(4,i=>rect(95+i*120,222,31,30,gold))+rect(305,236,57,23,light);
      if(id==='S18'){
        g+=rect(107,75,196,86,teal)+shape('M308 96H370L406 143V171H308Z',gold)
          +shape('M337 103H367L394 138H337Z',navy)+rect(111,162,288,12,steel)
          +rect(75,114,9,86,light)+line('M84 123h23',gold,4);
        a.IR=[79,119];
      }else{
        g+=shape('M65 61H399L375 144H91Z',teal)+repeat(8,i=>rect(99+37*i,67,8,72,navy))
          +rect(78,145,309,17,steel)+rect(48,185,496,13,gold);
        a.WHEEL=[371,181];a.RAIL=[471,190];
      }
      for(const x of [144,192,344])g+=dot(x,177,21,navy)+dot(x,177,10,light);
      Object.assign(a,{DECK:[280,208],IND:[464,96],CELL:[115,235],JBOX:[328,247],BASE:[480,264]});
    }
    return {geometry:g,anchors:a};
  }
  if(typeof module==='object'&&module.exports)module.exports=body;
  else root.EhmSchematic=body;
})(globalThis);
