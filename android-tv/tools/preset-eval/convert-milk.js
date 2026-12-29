#!/usr/bin/env node
// Convert a .milk preset file to Butterchurn JSON format
// Handles both EEL equation presets and comp shader presets
// Usage: node convert-milk.js path/to/preset.milk

const fs = require('fs');

const milkFile = process.argv[2];
if (!milkFile) {
  console.error('ERROR: Usage: node convert-milk.js <preset.milk>');
  process.exit(1);
}

try {
  const milkText = fs.readFileSync(milkFile, 'utf8');
  const preset = parseMilkPreset(milkText);
  console.log(JSON.stringify(preset));
} catch (e) {
  console.error('ERROR: ' + e.message);
  process.exit(1);
}

function parseMilkPreset(text) {
  const lines = text.split('\n').map(l => l.trim()).filter(l => l && !l.startsWith('['));

  const preset = {
    baseVals: {},
    shapes: [{baseVals:{}},{baseVals:{}},{baseVals:{}},{baseVals:{}}],
    waves: [{baseVals:{}},{baseVals:{}},{baseVals:{}},{baseVals:{}}],
    init_eqs_str: '',
    frame_eqs_str: '',
    pixel_eqs_str: '',
    warp: '',
    comp: '',
  };

  // Known base value keys (floats)
  const baseValKeys = new Set([
    'frating','fgammaadj','fdecay','fvideoechozoom','fvideoechoalpha',
    'nvideoechoorientation','nwavemode','badditivewaves','bwavedots',
    'bwavethick','bmodwavealphabyvolume','bmaximizewavecolor','btexwrap',
    'bdarkencenter','bredbluestereo','bbrighten','bdarken','bsolarize',
    'binvert','fwavealpha','fwavescale','fwavesmoothing','fwaveparam',
    'fmodwavealphastart','fmodwavealphaend','fwarpanimspeed','fwarpscale',
    'fzoomexponent','fshader','zoom','rot','cx','cy','dx','dy','warp',
    'sx','sy','wave_r','wave_g','wave_b','wave_x','wave_y',
    'ob_size','ob_r','ob_g','ob_b','ob_a','ib_size','ib_r','ib_g','ib_b','ib_a',
    'nmotionvectorsx','nmotionvectorsy','mv_dx','mv_dy','mv_l','mv_r','mv_g','mv_b','mv_a',
    'bmotionvectorson','mv_x','mv_y','rating','gammaadj','decay','echo_zoom',
    'echo_alpha','echo_orient','wave_mode','wave_thick','wave_brighten',
    'wave_a','wave_scale','wave_smoothing','modwavealphastart','modwavealphaend',
    'warpanimspeed','warpscale','zoomexp',
  ]);

  // Collect equations
  const perFrameEqs = [];
  const perPixelEqs = [];
  const initEqs = [];
  const warpLines = [];
  const compLines = [];

  let collectingWarp = false;
  let collectingComp = false;

  for (const line of lines) {
    // Warp shader lines
    if (line.startsWith('warp_')) {
      const content = line.replace(/^warp_\d+=`?/, '');
      warpLines.push(content);
      continue;
    }
    // Comp shader lines
    if (line.startsWith('comp_')) {
      const content = line.replace(/^comp_\d+=`?/, '');
      compLines.push(content);
      continue;
    }

    // Per-frame equations
    const pfMatch = line.match(/^per_frame_\d+=(.*)/);
    if (pfMatch) {
      perFrameEqs.push(pfMatch[1]);
      continue;
    }

    // Per-pixel equations
    const ppMatch = line.match(/^per_pixel_\d+=(.*)/);
    if (ppMatch) {
      perPixelEqs.push(ppMatch[1]);
      continue;
    }

    // Init equations
    const initMatch = line.match(/^per_frame_init_\d+=(.*)/);
    if (initMatch) {
      initEqs.push(initMatch[1]);
      continue;
    }

    // Wave equations
    const waveMatch = line.match(/^wavecode_(\d+)_per_frame(\d+)=(.*)/);
    if (waveMatch) {
      const idx = parseInt(waveMatch[1]);
      if (!preset.waves[idx]) preset.waves[idx] = {baseVals:{},init_eqs_str:'',frame_eqs_str:'',point_eqs_str:''};
      if (!preset.waves[idx].frame_eqs_str) preset.waves[idx].frame_eqs_str = '';
      preset.waves[idx].frame_eqs_str += compileEEL(waveMatch[3]) + ';';
      continue;
    }

    // Shape equations
    const shapeMatch = line.match(/^shapecode_(\d+)_per_frame(\d+)=(.*)/);
    if (shapeMatch) {
      const idx = parseInt(shapeMatch[1]);
      if (!preset.shapes[idx]) preset.shapes[idx] = {baseVals:{},init_eqs_str:'',frame_eqs_str:''};
      if (!preset.shapes[idx].frame_eqs_str) preset.shapes[idx].frame_eqs_str = '';
      preset.shapes[idx].frame_eqs_str += compileEEL(shapeMatch[3]) + ';';
      continue;
    }

    // Base values (key=value)
    const kvMatch = line.match(/^([a-zA-Z_]\w*)=([-\d.]+)/);
    if (kvMatch) {
      const key = kvMatch[1].toLowerCase();
      const val = parseFloat(kvMatch[2]);
      // Map old-style names to butterchurn names
      const nameMap = {
        'frating': 'rating', 'fgammaadj': 'gammaadj', 'fdecay': 'decay',
        'fvideoechozoom': 'echo_zoom', 'fvideoechoalpha': 'echo_alpha',
        'nvideoechoorientation': 'echo_orient', 'nwavemode': 'wave_mode',
        'bwavethick': 'wave_thick', 'badditivewaves': 'additive',
        'bwavedots': 'wave_dots', 'bmodwavealphabyvolume': 'modwavealphabyvolume',
        'bmaximizewavecolor': 'wave_brighten', 'btexwrap': 'wrap',
        'bdarkencenter': 'darken_center', 'bbrighten': 'brighten',
        'bdarken': 'darken', 'bsolarize': 'solarize', 'binvert': 'invert',
        'fwavealpha': 'wave_a', 'fwavescale': 'wave_scale',
        'fwavesmoothing': 'wave_smoothing', 'fwaveparam': 'wave_param',
        'fmodwavealphastart': 'modwavealphastart', 'fmodwavealphaend': 'modwavealphaend',
        'fwarpanimspeed': 'warpanimspeed', 'fwarpscale': 'warpscale',
        'fzoomexponent': 'zoomexp', 'fshader': 'shader',
        'nmotionvectorsx': 'mv_x', 'nmotionvectorsy': 'mv_y',
      };
      const mapped = nameMap[key] || key;
      preset.baseVals[mapped] = val;
      continue;
    }
  }

  // Compile EEL equations to butterchurn JS format
  if (initEqs.length > 0) {
    preset.init_eqs_str = initEqs.map(e => compileEEL(e)).join(';') + ';';
  }
  if (perFrameEqs.length > 0) {
    preset.frame_eqs_str = perFrameEqs.map(e => compileEEL(e)).join(';') + ';';
  }
  if (perPixelEqs.length > 0) {
    preset.pixel_eqs_str = perPixelEqs.map(e => compileEEL(e)).join(';') + ';';
  }

  // Shaders (raw — only works if in GLSL/WebGL format already)
  if (warpLines.length > 0) preset.warp = warpLines.join('\n');
  if (compLines.length > 0) preset.comp = compLines.join('\n');

  return preset;
}

// Compile Milkdrop EEL expression to Butterchurn JS
function compileEEL(expr) {
  let js = expr.trim();
  if (js.endsWith(';')) js = js.slice(0, -1);

  // EEL functions → JS
  js = js.replace(/\bsin\(/g, 'Math.sin(');
  js = js.replace(/\bcos\(/g, 'Math.cos(');
  js = js.replace(/\btan\(/g, 'Math.tan(');
  js = js.replace(/\babs\(/g, 'Math.abs(');
  js = js.replace(/\bsqrt\(/g, 'Math.sqrt(');
  js = js.replace(/\blog\(/g, 'Math.log(');
  js = js.replace(/\bexp\(/g, 'Math.exp(');
  js = js.replace(/\bfloor\(/g, 'Math.floor(');
  js = js.replace(/\bceil\(/g, 'Math.ceil(');
  js = js.replace(/\bpow\(/g, 'Math.pow(');
  js = js.replace(/\bmin\(/g, 'Math.min(');
  js = js.replace(/\bmax\(/g, 'Math.max(');
  js = js.replace(/\batan2\(/g, 'Math.atan2(');
  js = js.replace(/\batan\(/g, 'Math.atan(');
  js = js.replace(/\basin\(/g, 'Math.asin(');
  js = js.replace(/\bacos\(/g, 'Math.acos(');

  // EEL special functions
  js = js.replace(/\babove\(/g, 'above(');
  js = js.replace(/\bbelow\(/g, 'below(');
  js = js.replace(/\bequal\(/g, 'equal(');
  js = js.replace(/\bif\(/g, 'if(');
  js = js.replace(/\bmod\(/g, 'mod(');
  js = js.replace(/\bsigmoid\(/g, 'sigmoid(');
  js = js.replace(/\bbor\(/g, 'bor(');
  js = js.replace(/\bband\(/g, 'band(');
  js = js.replace(/\bbnot\(/g, 'bnot(');

  // Variables get 'a.' prefix (butterchurn namespace)
  // Skip: Math.*, function names, numbers
  const skipWords = new Set([
    'Math','above','below','equal','if','mod','sigmoid','bor','band','bnot',
    'pow','sin','cos','tan','abs','sqrt','log','exp','floor','ceil',
    'min','max','atan2','atan','asin','acos','E','PI',
  ]);
  js = js.replace(/\b([a-z_][a-z0-9_]*)\b/gi, (match) => {
    if (skipWords.has(match)) return match;
    return 'a.' + match;
  });

  return js;
}
