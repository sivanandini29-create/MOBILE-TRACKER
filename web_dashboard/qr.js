// Minimal zero-dependency QR Code SVG generator (ISO/IEC 18004, Byte mode, EC Level M, Versions 1-5).
// Supports UTF-8 payloads up to 84 bytes — zero external API calls.
(function () {
  "use strict";

  // Version specs for EC Level M: [size, dataBytesPerBlock, ecBytesPerBlock, numBlocks, alignmentCenters]
  const VERSION_SPECS = {
    1: { size: 21, dataPerBlock: 16, ecPerBlock: 10, blocks: 1, align: [] },
    2: { size: 25, dataPerBlock: 28, ecPerBlock: 16, blocks: 1, align: [6, 18] },
    3: { size: 29, dataPerBlock: 44, ecPerBlock: 26, blocks: 1, align: [6, 22] },
    4: { size: 33, dataPerBlock: 32, ecPerBlock: 18, blocks: 2, align: [6, 26] },
    5: { size: 37, dataPerBlock: 43, ecPerBlock: 24, blocks: 2, align: [6, 30] },
  };

  // GF(256) with primitive polynomial 0x11D
  const GF_EXP = new Uint8Array(512);
  const GF_LOG = new Uint8Array(256);
  (function initGF() {
    let x = 1;
    for (let i = 0; i < 255; i++) {
      GF_EXP[i] = x;
      GF_LOG[x] = i;
      x <<= 1;
      if (x & 0x100) x ^= 0x11d;
    }
    for (let i = 255; i < 512; i++) {
      GF_EXP[i] = GF_EXP[i - 255];
    }
  })();

  function gfMul(a, b) {
    if (a === 0 || b === 0) return 0;
    return GF_EXP[GF_LOG[a] + GF_LOG[b]];
  }

  function rsGeneratorPoly(ecLen) {
    let poly = new Uint8Array([1]);
    for (let i = 0; i < ecLen; i++) {
      const next = new Uint8Array(poly.length + 1);
      const factor = GF_EXP[i];
      for (let j = 0; j < poly.length; j++) {
        next[j] ^= poly[j];
        next[j + 1] ^= gfMul(poly[j], factor);
      }
      poly = next;
    }
    return poly;
  }

  function rsComputeEc(data, ecLen) {
    const gen = rsGeneratorPoly(ecLen);
    const rem = new Uint8Array(ecLen);
    for (let i = 0; i < data.length; i++) {
      const coef = data[i] ^ rem[0];
      rem.copyWithin(0, 1);
      rem[ecLen - 1] = 0;
      if (coef !== 0) {
        for (let j = 0; j < ecLen; j++) {
          rem[j] ^= gfMul(gen[j + 1], coef);
        }
      }
    }
    return rem;
  }

  function encodeDataBytes(text) {
    const bytes = new TextEncoder().encode(String(text || ""));
    let version = 0;
    for (let v = 1; v <= 5; v++) {
      const totalData = VERSION_SPECS[v].dataPerBlock * VERSION_SPECS[v].blocks;
      // 4-bit mode (0100) + 8-bit length + bytes = 2 header bytes (v1..v9)
      if (bytes.length + 2 <= totalData) {
        version = v;
        break;
      }
    }
    if (version === 0) {
      throw new Error("QR payload exceeds supported length (84 bytes).");
    }

    const spec = VERSION_SPECS[version];
    const totalData = spec.dataPerBlock * spec.blocks;
    const bits = [];
    const pushBits = (val, len) => {
      for (let i = len - 1; i >= 0; i--) {
        bits.push((val >>> i) & 1);
      }
    };

    pushBits(0b0100, 4); // Byte mode
    pushBits(bytes.length, 8); // Count (8 bits for versions 1-9)
    for (const b of bytes) pushBits(b, 8);

    // Terminator (up to 4 zero bits)
    const maxBits = totalData * 8;
    const term = Math.min(4, maxBits - bits.length);
    pushBits(0, term);

    // Byte align
    while (bits.length % 8 !== 0) bits.push(0);

    const codewords = [];
    for (let i = 0; i < bits.length; i += 8) {
      let byte = 0;
      for (let j = 0; j < 8; j++) byte = (byte << 1) | bits[i + j];
      codewords.push(byte);
    }
    const pads = [0xec, 0x11];
    let pIdx = 0;
    while (codewords.length < totalData) {
      codewords.push(pads[pIdx % 2]);
      pIdx++;
    }

    // Split into RS blocks and interleave
    const dataBlocks = [];
    const ecBlocks = [];
    let offset = 0;
    for (let b = 0; b < spec.blocks; b++) {
      const slice = Uint8Array.from(codewords.slice(offset, offset + spec.dataPerBlock));
      offset += spec.dataPerBlock;
      dataBlocks.push(slice);
      ecBlocks.push(rsComputeEc(slice, spec.ecPerBlock));
    }

    const interleaved = [];
    for (let i = 0; i < spec.dataPerBlock; i++) {
      for (let b = 0; b < spec.blocks; b++) interleaved.push(dataBlocks[b][i]);
    }
    for (let i = 0; i < spec.ecPerBlock; i++) {
      for (let b = 0; b < spec.blocks; b++) interleaved.push(ecBlocks[b][i]);
    }

    return { version, spec, interleaved };
  }

  function makeMatrix(size) {
    return Array.from({ length: size }, () => new Int8Array(size).fill(-1));
  }

  function placeFinder(modules, isFunc, r, c) {
    const size = modules.length;
    for (let dy = -1; dy <= 7; dy++) {
      for (let dx = -1; dx <= 7; dx++) {
        const y = r + dy;
        const x = c + dx;
        if (y < 0 || y >= size || x < 0 || x >= size) continue;
        const inBox = dy >= 0 && dy <= 6 && dx >= 0 && dx <= 6;
        const dark =
          inBox &&
          (dy === 0 ||
            dy === 6 ||
            dx === 0 ||
            dx === 6 ||
            (dy >= 2 && dy <= 4 && dx >= 2 && dx <= 4));
        modules[y][x] = dark ? 1 : 0;
        isFunc[y][x] = 1;
      }
    }
  }

  function placeAlignment(modules, isFunc, cy, cx) {
    for (let dy = -2; dy <= 2; dy++) {
      for (let dx = -2; dx <= 2; dx++) {
        const dark = Math.max(Math.abs(dx), Math.abs(dy)) !== 1;
        modules[cy + dy][cx + dx] = dark ? 1 : 0;
        isFunc[cy + dy][cx + dx] = 1;
      }
    }
  }

  function computeFormatBits(ecLevelBits, maskId) {
    // EC Level M = 00
    const data = (ecLevelBits << 3) | maskId;
    let rem = data << 10;
    for (let i = 14; i >= 10; i--) {
      if ((rem >>> i) & 1) rem ^= 0x537 << (i - 10);
    }
    return ((data << 10) | rem) ^ 0x5412;
  }

  function applyFormatBits(modules, isFunc, formatBits) {
    const size = modules.length;
    const bit = (i) => (formatBits >>> i) & 1;

    // Top-left around finder
    for (let i = 0; i <= 5; i++) {
      modules[8][i] = bit(14 - i);
      isFunc[8][i] = 1;
    }
    modules[8][7] = bit(8);
    isFunc[8][7] = 1;
    modules[8][8] = bit(7);
    isFunc[8][8] = 1;
    modules[7][8] = bit(6);
    isFunc[7][8] = 1;
    for (let i = 0; i <= 5; i++) {
      modules[5 - i][8] = bit(5 - i);
      isFunc[5 - i][8] = 1;
    }

    // Bottom-left & top-right
    for (let i = 0; i <= 6; i++) {
      modules[size - 1 - i][8] = bit(14 - i);
      isFunc[size - 1 - i][8] = 1;
    }
    for (let i = 0; i <= 7; i++) {
      modules[8][size - 8 + i] = bit(7 - i);
      isFunc[8][size - 8 + i] = 1;
    }
  }

  function maskFn(maskId, r, c) {
    switch (maskId) {
      case 0: return (r + c) % 2 === 0;
      case 1: return r % 2 === 0;
      case 2: return c % 3 === 0;
      case 3: return (r + c) % 3 === 0;
      case 4: return (Math.floor(r / 2) + Math.floor(c / 3)) % 2 === 0;
      case 5: return ((r * c) % 2) + ((r * c) % 3) === 0;
      case 6: return (((r * c) % 2) + ((r * c) % 3)) % 2 === 0;
      default: return (((r + c) % 2) + ((r * c) % 3)) % 2 === 0;
    }
  }

  function computePenalty(m) {
    const n = m.length;
    let penalty = 0;
    // Rule 1: runs of 5+
    for (let r = 0; r < n; r++) {
      let run = 1;
      for (let c = 1; c < n; c++) {
        if (m[r][c] === m[r][c - 1]) {
          run++;
          if (run === 5) penalty += 3;
          else if (run > 5) penalty += 1;
        } else {
          run = 1;
        }
      }
    }
    for (let c = 0; c < n; c++) {
      let run = 1;
      for (let r = 1; r < n; r++) {
        if (m[r][c] === m[r - 1][c]) {
          run++;
          if (run === 5) penalty += 3;
          else if (run > 5) penalty += 1;
        } else {
          run = 1;
        }
      }
    }
    // Rule 2: 2x2 blocks
    for (let r = 0; r < n - 1; r++) {
      for (let c = 0; c < n - 1; c++) {
        const v = m[r][c];
        if (v === m[r][c + 1] && v === m[r + 1][c] && v === m[r + 1][c + 1]) {
          penalty += 3;
        }
      }
    }
    // Rule 4: dark ratio
    let dark = 0;
    for (let r = 0; r < n; r++) {
      for (let c = 0; c < n; c++) {
        if (m[r][c] === 1) dark++;
      }
    }
    const pct = (dark * 100) / (n * n);
    penalty += Math.floor(Math.abs(pct - 50) / 5) * 10;
    return penalty;
  }

  function buildQrMatrix(text) {
    const { spec, interleaved } = encodeDataBytes(text);
    const size = spec.size;
    const base = makeMatrix(size);
    const isFunc = makeMatrix(size);

    // Finders + separators
    placeFinder(base, isFunc, 0, 0);
    placeFinder(base, isFunc, 0, size - 7);
    placeFinder(base, isFunc, size - 7, 0);

    // Alignment patterns (skip corners overlapping finders)
    for (const cy of spec.align) {
      for (const cx of spec.align) {
        if (
          (cy < 9 && cx < 9) ||
          (cy < 9 && cx > size - 10) ||
          (cy > size - 10 && cx < 9)
        ) {
          continue;
        }
        placeAlignment(base, isFunc, cy, cx);
      }
    }

    // Timing patterns
    for (let i = 8; i < size - 8; i++) {
      const dark = i % 2 === 0 ? 1 : 0;
      if (!isFunc[6][i]) {
        base[6][i] = dark;
        isFunc[6][i] = 1;
      }
      if (!isFunc[i][6]) {
        base[i][6] = dark;
        isFunc[i][6] = 1;
      }
    }

    // Dark module
    base[size - 8][8] = 1;
    isFunc[size - 8][8] = 1;

    // Reserve format areas
    applyFormatBits(base, isFunc, 0);

    // Place data bits (zigzag upward/downward right-to-left)
    const dataBits = [];
    for (const byte of interleaved) {
      for (let i = 7; i >= 0; i--) dataBits.push((byte >>> i) & 1);
    }

    let bitIdx = 0;
    let upward = true;
    for (let right = size - 1; right >= 1; right -= 2) {
      if (right === 6) right = 5;
      for (let step = 0; step < size; step++) {
        const r = upward ? size - 1 - step : step;
        for (let dx = 0; dx < 2; dx++) {
          const c = right - dx;
          if (isFunc[r][c] === 1) continue;
          base[r][c] = bitIdx < dataBits.length ? dataBits[bitIdx++] : 0;
        }
      }
      upward = !upward;
    }

    // Evaluate masks 0..7 and pick lowest penalty
    let bestMask = 0;
    let bestPenalty = Infinity;
    let bestMatrix = null;

    for (let mask = 0; mask < 8; mask++) {
      const trial = base.map((row) => Int8Array.from(row));
      const fnCopy = isFunc.map((row) => Int8Array.from(row));
      for (let r = 0; r < size; r++) {
        for (let c = 0; c < size; c++) {
          if (fnCopy[r][c] !== 1 && maskFn(mask, r, c)) {
            trial[r][c] ^= 1;
          }
        }
      }
      // EC Level M = 0 (binary 00)
      applyFormatBits(trial, fnCopy, computeFormatBits(0, mask));
      const p = computePenalty(trial);
      if (p < bestPenalty) {
        bestPenalty = p;
        bestMask = mask;
        bestMatrix = trial;
      }
    }

    return { matrix: bestMatrix, size, mask: bestMask };
  }

  function renderQrSvg(text, pxSize = 216, margin = 3) {
    const { matrix, size } = buildQrMatrix(text);
    const total = size + margin * 2;
    const rects = [];
    for (let r = 0; r < size; r++) {
      for (let c = 0; c < size; c++) {
        if (matrix[r][c] === 1) {
          rects.push(`M${c + margin},${r + margin}h1v1h-1z`);
        }
      }
    }
    return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${total} ${total}" width="${pxSize}" height="${pxSize}" shape-rendering="crispEdges" role="img" aria-label="Device pairing QR code"><rect width="${total}" height="${total}" fill="#ffffff"/><path d="${rects.join("")}" fill="#060911"/></svg>`;
  }

  window.SentinelQR = Object.freeze({
    renderSvg: renderQrSvg,
    buildMatrix: buildQrMatrix,
    computeFormatBits,
    encodeDataBytes,
    rsComputeEc,
  });
})();
