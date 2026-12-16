/* codex go
   The world behind the interface.
   A real-time 3D rooftop, toon-shaded with an ink outline, lit by the hour.
   Time is the fourth dimension here: every light, window and star is a function of the clock. */
(function () {
  const T = window.THREE;
  if (!T) { window.World = { ok: false }; window.Icons3D = { ok: false }; return; }
  const INK = 0x1D1A2B;
  const lerp = (a, b, t) => a + (b - a) * t;
  const clamp = (v, a, b) => Math.min(b, Math.max(a, v));
  const ease = (t) => t * t * (3 - 2 * t);

  // hour, sky top, sky mid, sky bottom, fog, hemisphere sky, hemisphere ground, sun colour, sun intensity, night amount
  const KEYS = [
    [0, '#060C36', '#14246C', '#2B3E98', '#1B2A70', '#4458C8', '#0A0F2E', '#93AAFF', .55, 1],
    [6, '#8E9BE0', '#F5BFB6', '#FFDDAA', '#F0C4B8', '#D4C2F4', '#B8705E', '#FF9A66', 1.0, .3],
    [12, '#5FB4EE', '#BFE3F7', '#FFF1D6', '#CFE8F5', '#E4F3FF', '#CDBB9C', '#FFF4D6', 1.15, 0],
    [18, '#2A2A80', '#C6507C', '#FFAE5A', '#C8607E', '#9A62BC', '#5E2C54', '#FF8A4A', .95, .7],
    [24, '#060C36', '#14246C', '#2B3E98', '#1B2A70', '#4458C8', '#0A0F2E', '#93AAFF', .55, 1],
  ];
  const GRAD = (() => { const d = new Uint8Array([70, 70, 70, 255, 150, 150, 150, 255, 215, 215, 215, 255, 255, 255, 255, 255]); const t = new T.DataTexture(d, 4, 1, T.RGBAFormat); t.minFilter = t.magFilter = T.NearestFilter; t.needsUpdate = true; return t; })();
  const toon = (color) => new T.MeshToonMaterial({ color, gradientMap: GRAD });
  const INKMAT = new T.MeshBasicMaterial({ color: INK, side: T.BackSide });
  const INKSOLID = new T.MeshBasicMaterial({ color: INK });
  const NORMAL_OUT = (t) => new T.ShaderMaterial({ uniforms: { t: { value: t } }, side: T.BackSide,
    vertexShader: 'uniform float t; void main(){ gl_Position = projectionMatrix * modelViewMatrix * vec4(position + normal * t, 1.0); }',
    fragmentShader: 'void main(){ gl_FragColor = vec4(0.114, 0.102, 0.169, 1.0); }' });

  // an ink outline: the same shape, slightly larger, drawn inside out
  function outline(mesh, t) {
    const g = mesh.geometry; if (!g.boundingBox) g.computeBoundingBox();
    const s = new T.Vector3(); g.boundingBox.getSize(s);
    const o = new T.Mesh(g, INKMAT);
    o.scale.set(1 + 2 * t / Math.max(s.x, .02), 1 + 2 * t / Math.max(s.y, .02), 1 + 2 * t / Math.max(s.z, .02));
    mesh.add(o); return mesh;
  }
  function box(parent, w, h, d, mat, x, y, z, line = .022) {
    const m = new T.Mesh(new T.BoxGeometry(w, h, d), mat); m.position.set(x, y, z); m.castShadow = true; m.receiveShadow = true;
    if (line) outline(m, line); parent.add(m); return m;
  }
  function cyl(parent, rt, rb, h, seg, mat, x, y, z, line = .018) {
    const m = new T.Mesh(new T.CylinderGeometry(rt, rb, h, seg), mat); m.position.set(x, y, z); m.castShadow = true;
    if (line) outline(m, line); parent.add(m); return m;
  }
  function ball(parent, r, mat, x, y, z, line = .02, sy = 1) {
    const g = new T.SphereGeometry(r, 18, 14); if (sy !== 1) g.scale(1, sy, 1);
    const m = new T.Mesh(g, mat); m.position.set(x, y, z); m.castShadow = true; if (line) outline(m, line); parent.add(m); return m;
  }
  function canvasTex(size, draw) { const c = document.createElement('canvas'); c.width = c.height = size; draw(c.getContext('2d'), size); const t = new T.CanvasTexture(c); return t; }

  const W = { ok: false, hour: 12, mode: 'idle', stage: 3 };
  let renderer, scene, cam, sky, hemi, sun, amb, lampLight, lantern, stars, sunS, moonS, pet, blob, train, sigR, sigG, clouds = [], windows = [], bursts = [];
  const rig = { z: 10.5, zT: 10.5, off: 280, offT: 280, ty: .49, tyT: .49, tz: 0, tzT: 0, tx: .3, px: 0, py: 0, pxT: 0, pyT: 0, sc: 0, trainX: -.9, trainT: -.9 };
  const petS = { x: 0, y: 0, lean: 0, squash: 0, sqV: 0, tex: null };
  let time = 0, night = 0;

  W.init = function (canvas) {
    try {
      renderer = new T.WebGLRenderer({ canvas, antialias: true, alpha: false, powerPreference: 'high-performance' });
    } catch (e) { return false; }
    renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 2));
    renderer.setSize(360, 780, false);
    renderer.shadowMap.enabled = true; renderer.shadowMap.type = T.PCFSoftShadowMap;
    scene = new T.Scene(); scene.fog = new T.Fog(0xCFE8F5, 13, 62);
    cam = new T.PerspectiveCamera(40, 360 / 1060, .1, 200);

    sky = new T.Mesh(new T.SphereGeometry(90, 24, 16), new T.ShaderMaterial({ side: T.BackSide, fog: false, depthWrite: false,
      uniforms: { top: { value: new T.Color() }, mid: { value: new T.Color() }, bot: { value: new T.Color() } },
      vertexShader: 'varying vec3 vP; void main(){ vP = position; gl_Position = projectionMatrix * modelViewMatrix * vec4(position, 1.0); }',
      fragmentShader: 'uniform vec3 top; uniform vec3 mid; uniform vec3 bot; varying vec3 vP; void main(){ float h = normalize(vP).y; vec3 c = mix(bot, mid, smoothstep(-0.03, 0.16, h)); c = mix(c, top, smoothstep(0.14, 0.55, h)); gl_FragColor = vec4(c, 1.0); }' }));
    scene.add(sky);
    hemi = new T.HemisphereLight(0xffffff, 0x888888, .46); scene.add(hemi);
    amb = new T.AmbientLight(0xffffff, .07); scene.add(amb);
    sun = new T.DirectionalLight(0xffffff, 1); sun.castShadow = true; sun.shadow.mapSize.set(1024, 1024);
    const sc = sun.shadow.camera; sc.left = -4; sc.right = 4; sc.top = 4; sc.bottom = -4; sc.near = .5; sc.far = 40; sun.shadow.bias = -.002;
    scene.add(sun); scene.add(sun.target);

    // celestial bodies are painted, like cels held behind the set
    sunS = new T.Sprite(new T.SpriteMaterial({ fog: false, depthWrite: false, map: canvasTex(256, (c, s) => {
      c.translate(s / 2, s / 2); c.strokeStyle = '#FFC83D'; c.lineWidth = 5; c.lineCap = 'round';
      for (let i = 0; i < 28; i++) { const a = i / 28 * Math.PI * 2, r = i % 2 ? 104 : 120; c.beginPath(); c.moveTo(Math.cos(a) * 78, Math.sin(a) * 78); c.lineTo(Math.cos(a) * r, Math.sin(a) * r); c.stroke(); }
      c.fillStyle = '#FFC83D'; c.beginPath(); c.arc(0, 0, 62, 0, 7); c.fill(); c.strokeStyle = '#1D1A2B'; c.lineWidth = 4; c.stroke();
    }) }));
    sunS.scale.set(2.7, 2.7, 1); scene.add(sunS);
    moonS = new T.Sprite(new T.SpriteMaterial({ fog: false, depthWrite: false, map: canvasTex(256, (c, s) => {
      const g = c.createRadialGradient(128, 128, 30, 128, 128, 126); g.addColorStop(0, 'rgba(255,231,166,.3)'); g.addColorStop(1, 'rgba(255,231,166,0)'); c.fillStyle = g; c.fillRect(0, 0, s, s);
      c.fillStyle = '#FFE7A6'; c.beginPath(); c.arc(128, 128, 62, 0, 7); c.fill();
      c.globalCompositeOperation = 'destination-out'; c.beginPath(); c.arc(154, 110, 54, 0, 7); c.fill();
    }) }));
    moonS.scale.set(2.8, 2.8, 1); scene.add(moonS);
    const sp = new Float32Array(360 * 3); for (let i = 0; i < 360; i++) { sp[i * 3] = (Math.random() - .5) * 30; sp[i * 3 + 1] = Math.random() * 16 - 1; sp[i * 3 + 2] = -48 - Math.random() * 6; }
    const sg = new T.BufferGeometry(); sg.setAttribute('position', new T.BufferAttribute(sp, 3));
    stars = new T.Points(sg, new T.PointsMaterial({ color: 0xFFE7A6, size: 2.2, sizeAttenuation: false, transparent: true, opacity: 0, fog: false, depthWrite: false })); scene.add(stars);

    buildSet();
    W.ok = true; W.setTime(W.hour, true);
    return true;
  };

  function buildSet() {
    const zinc = toon(0x8FA9C4), zinc2 = toon(0x7391B0), wall = toon(0xFBEBCF), wall2 = toon(0xEED7B2), brick = toon(0xCB7049), potM = toon(0xE58A58), leaf = toon(0x4E9F6E), red = toon(0xFF4B33), far = toon(0x9CBBDD), white = toon(0xFFF8EC);
    const set = new T.Group(); scene.add(set);

    // the ledge the companion stands on, and its iron rail
    const ledge = box(set, 7, .5, 2.4, zinc2, .3, -.25, -.25, .02); ledge.receiveShadow = true;
    for (let x = -3; x <= 3.6; x += .5) box(set, .012, .5, 2.4, INKSOLID, x, -.25, -.248, 0);
    const railZ = .82;
    box(set, 7, .022, .022, INKSOLID, .3, .215, railZ, 0); box(set, 7, .022, .022, INKSOLID, .3, .02, railZ, 0);
    const bar = new T.CylinderGeometry(.008, .008, .2, 6), curl = new T.TorusGeometry(.03, .006, 6, 14, Math.PI * 1.5);
    for (let x = -1.3; x <= 1.9; x += .13) { const b = new T.Mesh(bar, INKSOLID); b.position.set(x, .118, railZ); set.add(b); const c = new T.Mesh(curl, INKSOLID); c.position.set(x + .065, .118, railZ); c.rotation.z = (Math.round(x * 100) % 2 ? 1 : -1) * .8; set.add(c); }

    // street lamp
    cyl(set, .028, .04, 1.36, 8, INKSOLID, -.72, .68, .1, 0);
    lantern = new T.Mesh(new T.CylinderGeometry(.1, .062, .22, 4), new T.MeshBasicMaterial({ color: 0xE8F2F4 })); lantern.position.set(-.72, 1.46, .1); lantern.rotation.y = Math.PI / 4; outline(lantern, .016); set.add(lantern);
    const cap = new T.Mesh(new T.ConeGeometry(.15, .1, 4), INKSOLID); cap.position.set(-.72, 1.62, .1); cap.rotation.y = Math.PI / 4; set.add(cap);
    lampLight = new T.PointLight(0xFFC060, 0, 5, 2); lampLight.position.set(-.72, 1.42, .3); scene.add(lampLight);

    // geraniums
    [[-.3, .12], [.0, .22]].forEach(([x, z]) => { cyl(set, .11, .08, .16, 12, potM, x, .08, z); ball(set, .1, leaf, x - .05, .22, z, .014); ball(set, .11, leaf, x + .06, .23, z, .014); ball(set, .1, leaf, x, .31, z, .014); [[-.08, .28, .08], [.05, .36, .07], [.1, .22, .09]].forEach(([a, b, c]) => ball(set, .034, red, x + a, b, z + c, 0)); });

    // the roofs across the street
    const litM = new T.MeshBasicMaterial({ color: 0x3B4A70 });
    let rs = 7; const rnd = () => (rs = (rs * 9301 + 49297) % 233280) / 233280;
    let x = -3.6;
    while (x < 4.4) {
      const w = 1.1 + rnd() * .8, top = -.55 + rnd() * 1.0, d = 1.6, z = -5 - rnd() * 1.2, cx = x + w / 2, rh = .34 + rnd() * .14;
      box(set, w, 9, d, wall, cx, top - 4.5, z, .03); box(set, w + .08, .06, d + .08, wall2, cx, top - .03, z, .012);
      const rg = new T.CylinderGeometry(.5 * .74, .5, rh, 4, 1); rg.rotateY(Math.PI / 4); rg.scale(w / .7071 * 1.03, 1, d / .7071 * 1.03);
      const roof = new T.Mesh(rg, zinc); roof.position.set(cx, top + rh / 2, z); roof.castShadow = true; outline(roof, .03); set.add(roof);
      const nd = Math.max(1, Math.round(w / .5));
      for (let i = 0; i < nd; i++) { const dx = x + w / nd * (i + .5); box(set, .2, .22, .2, wall, dx, top + .14, z + d / 2 - .02, .014); addWindow(set, dx, top + .15, z + d / 2 + .085, .1, .13, litM, rnd()); }
      const chx = x + .25 + rnd() * (w - .5); box(set, .36, .3, .2, brick, chx, top + rh + .13, z - .2, .016);
      for (let i = 0; i < 4; i++) cyl(set, .028, .034, .14, 8, potM, chx - .12 + i * .08, top + rh + .35, z - .2, .01);
      const cols = Math.max(2, Math.floor(w / .36));
      for (let r = 0; r < 5; r++) for (let k = 0; k < cols; k++) addWindow(set, x + w / cols * (k + .5), top - .34 - r * .56, z + d / 2 + .012, .15, .26, litM, rnd());
      x += w + .04;
    }

    // far: the hill, the tower, a line of roofs. No outline out here; the air takes it.
    let fx = -9;
    while (fx < 9) { const w = .7 + rnd() * .9, h = .8 + rnd() * 1.5; const m = new T.Mesh(new T.BoxGeometry(w, h + 6, .8), far); m.position.set(fx + w / 2, h / 2 - 3.2, -20); set.add(m); fx += w + .05; }
    const tw = new T.Group(); tw.position.set(-1.7, -1.1, -23); set.add(tw);
    [[1.05, .5, 1.5, .75], [.5, .2, 1.5, 2.25], [.2, .03, 2.6, 4.3]].forEach(([rb, rt, h, y]) => { const m = new T.Mesh(new T.CylinderGeometry(rt, rb, h, 4), far); m.position.y = y; m.rotation.y = Math.PI / 4; tw.add(m); });
    [[1.1, .12, 1.5], [.52, .1, 3.0]].forEach(([w, h, y]) => { const m = new T.Mesh(new T.BoxGeometry(w, h, w), far); m.position.y = y; tw.add(m); });
    const hill = new T.Mesh(new T.SphereGeometry(3.4, 20, 12), far); hill.scale.set(1.2, .36, .5); hill.position.set(2.9, -.9, -23); set.add(hill);
    const sacre = new T.Group(); sacre.position.set(2.7, .2, -22.6); set.add(sacre);
    sacre.add(new T.Mesh(new T.BoxGeometry(1.5, .9, .6), far));
    [[0, .95, .44, 1.5], [-.55, .62, .2, 1.3], [.55, .62, .2, 1.3]].forEach(([dx, y, r, sy]) => { const m = new T.Mesh(new T.SphereGeometry(r, 14, 10), far); m.scale.y = sy; m.position.set(dx, y, 0); sacre.add(m); });

    // the viaduct and the train
    box(set, 16, .14, .5, wall2, 0, .82, -9, .02);
    for (let px = -7; px <= 7; px += 1.15) box(set, .22, 3.4, .4, wall2, px, -.95, -9, .02);
    train = new T.Group(); train.position.set(rig.trainX, .98, -9); set.add(train);
    const glass = new T.MeshBasicMaterial({ color: 0x1D1A2B });
    for (let i = 0; i < 4; i++) { const cx = -i * .56; box(train, .53, .19, .25, white, cx, .1, 0, .016); box(train, .53, .036, .256, red, cx, .06, 0, 0); box(train, .45, .05, .256, glass, cx, .13, 0, 0); }
    const nose = ball(train, .2, white, .31, .09, 0, .016, 1); nose.scale.set(1, .47, .62); box(train, .12, .05, .2, glass, .36, .13, 0, 0);
    cyl(set, .018, .018, .5, 6, INKSOLID, -.3, 1.14, -8.7, 0); box(set, .09, .2, .06, INKSOLID, -.3, 1.44, -8.7, 0);
    sigR = new T.Mesh(new T.SphereGeometry(.03, 10, 8), new T.MeshBasicMaterial({ color: 0x442222 })); sigR.position.set(-.3, 1.49, -8.66); set.add(sigR);
    sigG = new T.Mesh(new T.SphereGeometry(.03, 10, 8), new T.MeshBasicMaterial({ color: 0x224433 })); sigG.position.set(-.3, 1.4, -8.66); set.add(sigG);

    // clouds you could pick up
    const cm = toon(0xFFFFFF); cm.emissive = new T.Color(0x333333);
    [[-1.8, 4.4, -15, 1], [2.6, 5.4, -19, 1.3], [-4.2, 3.4, -24, 1.5], [4.6, 3.2, -17, .9], [.6, 6.4, -27, 1.6]].forEach(([cx, cy, cz, s], n) => {
      const g = new T.Group(); g.position.set(cx, cy, cz); g.userData = { x: cx, v: .05 + n * .012 };
      [[-.6, 0, .42], [-.15, .16, .58], [.42, .1, .5], [.85, -.04, .36], [.1, -.1, .5]].forEach(([dx, dy, r]) => ball(g, r * s, cm, dx * s, dy * s, 0, .03 * s, .78));
      g.traverse((m) => { m.castShadow = false; }); set.add(g); clouds.push(g);
    });

    // the companion: a painted cut-out standing in the set, with its own ink line
    pet = new T.Mesh(new T.PlaneGeometry(1.26, 1.26), new T.ShaderMaterial({ transparent: true, depthWrite: false, fog: false,
      uniforms: { map: { value: null }, px: { value: new T.Vector2(.007, .007) }, tint: { value: new T.Color(1, 1, 1) } },
      vertexShader: 'varying vec2 vUv; void main(){ vUv = uv; gl_Position = projectionMatrix * modelViewMatrix * vec4(position, 1.0); }',
      fragmentShader: 'uniform sampler2D map; uniform vec2 px; uniform vec3 tint; varying vec2 vUv; void main(){ vec4 c = texture2D(map, vUv); float o = 0.0; for (int i = 0; i < 8; i++) { float a = float(i) * 0.7853982; o = max(o, texture2D(map, vUv + vec2(cos(a), sin(a)) * px).a); } float al = max(c.a, o); if (al < 0.03) discard; vec3 col = mix(vec3(0.114, 0.102, 0.169), c.rgb * tint, c.a); gl_FragColor = vec4(col, al); }' }));
    pet.renderOrder = 5; pet.visible = false; scene.add(pet);
    blob = new T.Mesh(new T.CircleGeometry(.4, 24), new T.MeshBasicMaterial({ color: 0x1D1A2B, transparent: true, opacity: .22, depthWrite: false })); blob.rotation.x = -Math.PI / 2; blob.position.set(.87, .006, .02); blob.scale.set(1, .5, 1); scene.add(blob);
  }
  function addWindow(parent, x, y, z, w, h, mat, th) {
    const m = new T.Mesh(new T.PlaneGeometry(w, h), mat.clone()); m.position.set(x, y, z); m.userData.th = .2 + th * .72; parent.add(m); windows.push(m);
    const f = new T.Mesh(new T.PlaneGeometry(w + .03, h + .03), INKSOLID); f.position.set(x, y, z - .004); parent.add(f);
  }

  /* 4D: everything below is a function of the hour */
  W.setTime = function (h, force) {
    h = ((h % 24) + 24) % 24; if (!force && Math.abs(h - W.hour) < .001) return; W.hour = h; if (!W.ok) return;
    let i = 0; while (i < KEYS.length - 2 && h >= KEYS[i + 1][0]) i++;
    const a = KEYS[i], b = KEYS[i + 1], t = ease(clamp((h - a[0]) / (b[0] - a[0]), 0, 1));
    const col = (k) => new T.Color(a[k]).lerp(new T.Color(b[k]), t);
    sky.material.uniforms.top.value.copy(col(1)); sky.material.uniforms.mid.value.copy(col(2)); sky.material.uniforms.bot.value.copy(col(3));
    scene.fog.color.copy(col(4)); hemi.color.copy(col(5)); hemi.groundColor.copy(col(6)); sun.color.copy(col(7)); sun.intensity = lerp(a[8], b[8], t) * .62;
    night = lerp(a[9], b[9], t);
    const day = h >= 6 && h <= 18, sa = Math.PI - (h - 6) / 12 * Math.PI, hm = h < 6 ? h + 24 : h, ma = Math.PI - (hm - 18) / 12 * Math.PI;
    sunS.position.set(Math.cos(sa) * 3.5 + 1.7, Math.sin(sa) * 5.1 + .2, -40); sunS.visible = day;
    moonS.position.set(Math.cos(ma) * 3.4 + 1.6, Math.sin(ma) * 5.0 + .4, -40); moonS.visible = !day;
    const la = day ? sa : ma; sun.position.set(Math.cos(la) * 12 + .3, Math.max(2.2, Math.sin(la) * 12), 7); sun.target.position.set(.3, 0, 0);
    stars.material.opacity = clamp((night - .45) * 2.2, 0, 1);
    windows.forEach((w) => { const on = night > w.userData.th; w.material.color.set(on ? 0xFFD37A : 0x3B4A70); });
    const lampOn = clamp((night - .4) * 4, 0, 1); lampLight.intensity = lampOn * 1.5; lantern.material.color.set(0xE8F2F4).lerp(new T.Color(0xFFCB6B), lampOn);
    if (pet) pet.material.uniforms.tint.value.setRGB(1, 1, 1).lerp(col(5), night * .5);
    blob.material.opacity = lerp(.24, .1, night);
  };
  W.setPet = function (url) {
    if (!W.ok || !url) return;
    new T.TextureLoader().load(url, (tex) => { tex.minFilter = T.LinearFilter; tex.generateMipmaps = false; pet.material.uniforms.map.value = tex; pet.visible = true; });
  };
  W.setMode = function (m) {
    W.mode = m;
    if (m === 'voice') { rig.zT = 6.6; rig.offT = 286; rig.tyT = .62; rig.tzT = 0; }
    else if (m === 'train') { rig.zT = 5.2; rig.offT = 372; rig.tyT = 1.04; rig.tzT = -9; }   // look past the companion, at the viaduct
    else { rig.zT = 10.5; rig.offT = 280; rig.tyT = .49; rig.tzT = 0; }
  };
  W.setStage = function (s) {
    if (!W.ok) return; W.stage = s;
    rig.trainT = [-2.5, -1.95, -1.4, -.9, 7.5][clamp(s, 0, 4)];
    if (s === 0 && rig.trainX > -2.4) { rig.trainX = -6; }
    sigR.material.color.set(s === 3 ? 0xFF3322 : 0x442222); sigG.material.color.set(s === 4 ? 0x33FF99 : 0x224433);
  };
  W.pointer = (nx, ny) => { rig.pxT = nx; rig.pyT = ny; };
  W.scroll = (y) => { rig.sc = y; };
  W.pet = (x, y, lean) => { petS.x = x; petS.y = y; petS.lean = lean; };
  W.petShown = (v) => { if (pet) { pet.userData.hide = !v; } };
  W.poke = () => { petS.sqV = -7; };
  W.fireworks = function () {
    if (!W.ok) return;
    const cols = [0xFF4B33, 0xFFC83D, 0x7C93FF, 0x16B39E, 0xFF9BBD];
    [[-.6, 3.0], [.9, 3.6], [.2, 2.6]].forEach(([cx, cy], n) => setTimeout(() => {
      const N = 90, p = new Float32Array(N * 3), c = new Float32Array(N * 3), v = [];
      for (let i = 0; i < N; i++) { p[i * 3] = cx; p[i * 3 + 1] = cy; p[i * 3 + 2] = -8; const a = Math.random() * 6.283, e = Math.acos(2 * Math.random() - 1), s = 1.6 + Math.random() * 1.4; v.push([Math.sin(e) * Math.cos(a) * s, Math.cos(e) * s, Math.sin(e) * Math.sin(a) * s * .3]); const k = new T.Color(cols[(i + n) % 5]); c[i * 3] = k.r; c[i * 3 + 1] = k.g; c[i * 3 + 2] = k.b; }
      const g = new T.BufferGeometry(); g.setAttribute('position', new T.BufferAttribute(p, 3)); g.setAttribute('color', new T.BufferAttribute(c, 3));
      const m = new T.Points(g, new T.PointsMaterial({ size: 5, sizeAttenuation: false, vertexColors: true, transparent: true, blending: T.AdditiveBlending, depthWrite: false, fog: false }));
      scene.add(m); bursts.push({ m, v, life: 0 });
    }, n * 260));
  };

  W.frame = function (dt) {
    if (!W.ok) return; time += dt;
    const k = Math.min(1, dt * 3.2);
    rig.z += (rig.zT - rig.z) * k; rig.off += (rig.offT - rig.off) * k; rig.ty += (rig.tyT - rig.ty) * k;
    rig.px += (rig.pxT - rig.px) * Math.min(1, dt * 4); rig.py += (rig.pyT - rig.py) * Math.min(1, dt * 4);
    const voice = W.mode === 'voice', tr = W.mode === 'train';
    const sc = voice || tr ? 0 : rig.sc;
    rig.tz += (rig.tzT - rig.tz) * k;
    const wantX = voice ? .72 : tr ? clamp(rig.trainX, -3, .4) * .55 + .1 : .3 + rig.px * .05; rig.tx += (wantX - rig.tx) * k;
    cam.position.set(.3 + rig.px * (tr ? .2 : .34) + Math.sin(time * .35) * .05, 1.0 + rig.py * .16 + Math.sin(time * .5) * .025 + sc * .0042, rig.z);
    cam.lookAt(rig.tx, rig.ty + sc * .0014, rig.tz);
    cam.setViewOffset(360, 1060, 0, rig.off, 360, 780);
    // the train answers to the task
    rig.trainX += (rig.trainT - rig.trainX) * Math.min(1, dt * (W.stage === 4 ? .9 : 1.5)); train.position.x = rig.trainX; train.position.y = .98 + Math.sin(time * 22) * .0025;
    clouds.forEach((c) => { c.position.x = c.userData.x + Math.sin(time * c.userData.v + c.userData.x) * .9; });
    stars.rotation.z = time * .004; sunS.material.rotation = time * .05;
    // the companion: follows the hand, squashes when poked, always faces the lens
    petS.sqV += (0 - petS.squash) * 180 * dt; petS.sqV *= Math.pow(.0009, dt); petS.squash += petS.sqV * dt;
    const breathe = Math.sin(time * 1.35) * .012, u = 1 / 138.6;
    pet.visible = !!pet.material.uniforms.map.value && !pet.userData.hide;
    pet.position.set(.87 + petS.x * u, .575 - petS.y * u + breathe * .4, .04);
    pet.quaternion.copy(cam.quaternion); pet.rotateZ(-petS.lean * Math.PI / 180);
    pet.scale.set(1 - petS.squash * .5 - breathe * .5, 1 + petS.squash + breathe, 1);
    const lift = clamp(-petS.y * u, 0, 2);
    blob.visible = pet.visible; blob.position.x = .87 + petS.x * u; blob.scale.set(1 - lift * .3, .5 - lift * .15, 1);
    for (let i = bursts.length - 1; i >= 0; i--) {
      const b = bursts[i]; b.life += dt; const p = b.m.geometry.attributes.position;
      for (let j = 0; j < b.v.length; j++) { b.v[j][1] -= 1.6 * dt; p.array[j * 3] += b.v[j][0] * dt; p.array[j * 3 + 1] += b.v[j][1] * dt; p.array[j * 3 + 2] += b.v[j][2] * dt; }
      p.needsUpdate = true; b.m.material.opacity = clamp(1.4 - b.life * .8, 0, 1);
      if (b.life > 1.8) { scene.remove(b.m); b.m.geometry.dispose(); bursts.splice(i, 1); }
    }
    renderer.render(scene, cam);
  };
  window.World = W;

  /* ── 3D icons: small toon objects, each drawn into its own tile ── */
  const I3 = { ok: false, list: [] };
  let ir, isc, icam, models = {};
  I3.init = function () {
    try { ir = new T.WebGLRenderer({ antialias: true, alpha: true }); } catch (e) { return false; }
    ir.setSize(176, 176, false); ir.setClearColor(0x000000, 0);
    isc = new T.Scene(); icam = new T.PerspectiveCamera(30, 1, .1, 20); icam.position.set(0, .25, 5.2); icam.lookAt(0, 0, 0);
    isc.add(new T.HemisphereLight(0xffffff, 0x8888aa, .95)); const d = new T.DirectionalLight(0xffffff, .75); d.position.set(2.5, 4, 3.5); isc.add(d);
    const sunM = toon(0xFFC83D), cream = toon(0xFFF8EC), redM = toon(0xFF4B33), blueM = toon(0x2B4BFF), inkM = toon(0x2A2638), mintM = toon(0x16B39E);
    const lineN = NORMAL_OUT(.045);
    const smooth = (mesh) => { const o = new T.Mesh(mesh.geometry, lineN); mesh.add(o); return mesh; };
    const mk = (name, fn) => { const g = new T.Group(); fn(g); g.visible = false; isc.add(g); models[name] = g; };
    mk('bolt', (g) => { const s = new T.Shape(); [[.15, 1.1], [-.62, -.12], [-.08, -.12], [-.3, -1.1], [.62, .2], [.08, .2]].forEach(([x, y], i) => (i ? s.lineTo(x, y) : s.moveTo(x, y))); const geo = new T.ExtrudeGeometry(s, { depth: .34, bevelEnabled: true, bevelSize: .05, bevelThickness: .05, bevelSegments: 2 }); geo.center(); const m = new T.Mesh(geo, sunM); outline(m, .05); g.add(m); });
    mk('call', (g) => { const m = smooth(new T.Mesh(new T.TorusGeometry(.72, .17, 12, 26, Math.PI * .92), redM)); m.rotation.z = Math.PI * .04; m.position.y = -.42; g.add(m); [[-.72, -.36], [.71, -.26]].forEach(([x, y]) => { const e = new T.Mesh(new T.BoxGeometry(.5, .34, .44), redM); e.position.set(x, y, 0); outline(e, .045); g.add(e); }); g.rotation.z = .5; });
    mk('screen', (g) => { const b = new T.Mesh(new T.BoxGeometry(1.7, 1.12, .16), inkM); outline(b, .05); b.position.y = .22; g.add(b); const f = new T.Mesh(new T.BoxGeometry(1.5, .92, .02), blueM); f.position.set(0, .22, .1); g.add(f); const dot = new T.Mesh(new T.CircleGeometry(.13, 20), new T.MeshBasicMaterial({ color: 0xFFC83D })); dot.position.set(-.3, .32, .115); g.add(dot); const st = new T.Mesh(new T.CylinderGeometry(.09, .09, .4, 10), cream); st.position.y = -.5; outline(st, .04); g.add(st); const ba = new T.Mesh(new T.CylinderGeometry(.5, .56, .1, 20), cream); ba.position.y = -.74; outline(ba, .04); g.add(ba); });
    mk('bell', (g) => { const pts = [[0, -.62], [.8, -.62], [.8, -.52], [.56, -.3], [.5, .1], [.42, .5], [.22, .74], [0, .78]].map(([x, y]) => new T.Vector2(x, y)); const m = smooth(new T.Mesh(new T.LatheGeometry(pts, 28), sunM)); g.add(m); const c = smooth(new T.Mesh(new T.SphereGeometry(.17, 14, 10), redM)); c.position.y = -.74; g.add(c); const t = smooth(new T.Mesh(new T.SphereGeometry(.1, 12, 8), sunM)); t.position.y = .86; g.add(t); });
    mk('lens', (g) => { const r = smooth(new T.Mesh(new T.TorusGeometry(.6, .12, 12, 30), inkM)); r.position.set(-.18, .2, 0); g.add(r); const gl = new T.Mesh(new T.CircleGeometry(.6, 30), new T.MeshBasicMaterial({ color: 0xBFE3F7, transparent: true, opacity: .75, side: T.DoubleSide })); gl.position.set(-.18, .2, 0); g.add(gl); const h = new T.Mesh(new T.CylinderGeometry(.11, .13, .9, 12), mintM); h.position.set(.62, -.6, 0); h.rotation.z = Math.PI / 4; outline(h, .045); g.add(h); });
    mk('heart', (g) => { const s = new T.Shape(); s.moveTo(0, -.75); s.bezierCurveTo(-1.3, .05, -.75, 1.05, 0, .45); s.bezierCurveTo(.75, 1.05, 1.3, .05, 0, -.75); const geo = new T.ExtrudeGeometry(s, { depth: .32, bevelEnabled: true, bevelSize: .08, bevelThickness: .08, bevelSegments: 3 }); geo.center(); const m = new T.Mesh(geo, redM); outline(m, .05); g.add(m); });
    I3.ok = true; return true;
  };
  I3.attach = function (root) {
    I3.list = I3.list.filter((c) => c.isConnected);
    root.querySelectorAll('canvas[data-i3]').forEach((c) => {
      if (c._i3 || !models[c.dataset.i3]) return; c._i3 = { ctx: c.getContext('2d'), rot: Math.random() * 6, spin: 0, hop: 0 };
      c.width = c.height = 176; I3.list.push(c);
      const host = c.closest('[data-i3host]') || c;
      host.addEventListener('pointerenter', () => { c._i3.spin = 7; });
      host.addEventListener('pointerdown', () => { c._i3.spin = 14; c._i3.hop = 1; });
    });
  };
  I3.frame = function (dt, t) {
    if (!I3.ok) return;
    I3.list.forEach((c) => {
      if (!c.isConnected) return; const s = c._i3, g = models[c.dataset.i3];
      s.spin *= Math.pow(.06, dt); s.hop *= Math.pow(.02, dt); s.rot += (.7 + s.spin) * dt;
      g.visible = true; g.rotation.y = s.rot; g.rotation.x = Math.sin(t * 1.3 + s.rot) * .12; g.position.y = Math.sin(t * 1.8 + s.rot) * .06 + Math.sin(s.hop * Math.PI) * .5;
      ir.render(isc, icam); g.visible = false;
      s.ctx.clearRect(0, 0, 176, 176); s.ctx.drawImage(ir.domElement, 0, 0, 176, 176);
    });
  };
  window.Icons3D = I3;
})();
