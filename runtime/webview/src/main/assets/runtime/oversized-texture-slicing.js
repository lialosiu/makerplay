(function () {
  "use strict";
  if (globalThis.__makerplayOversizedTextureSlicing) return;
  globalThis.__makerplayOversizedTextureSlicing = true;

  const nativeDrawImage = CanvasRenderingContext2D.prototype.drawImage;
  // Limits belong to GL contexts; frame caches belong to game texture objects,
  // not filenames, since different sources can share the same URL.
  const limits = new WeakMap();
  const frameCache = new WeakMap();
  const retiredTextures = new Set();
  const warnedSources = new WeakSet();
  let maxTextureSize = 4096;
  let renderDepth = 0;

  function retirePieces(texture) {
    const cached = frameCache.get(texture);
    if (!cached) return;
    cached.pieces.forEach(piece => retiredTextures.add(piece.texture));
    frameCache.delete(texture);
  }

  function sourceSize(source) {
    return [source.naturalWidth || source.width, source.naturalHeight || source.height];
  }

  function renderPieces(pixi, texture, source, limit) {
    const base = texture.baseTexture;
    const frame = texture.frame;
    const resolution = base.resolution || 1;
    const [width, height] = sourceSize(source);
    // MV sprites reuse Texture objects while changing frames. Include update
    // counters and source identity so cached pixels cannot follow an old frame.
    const key = [
      frame.x, frame.y, frame.width, frame.height, resolution, limit,
      width, height, source.currentSrc || source.src, base.scaleMode,
      base.premultipliedAlpha, base._updateID, base.dirtyId, texture._updateID,
    ].join("|");
    const cached = frameCache.get(texture);
    if (cached && cached.source === source && cached.key === key) return cached.pieces;

    const pieces = [];
    // Pixi frames use logical units, while Canvas crops use physical pixels.
    const left = frame.x * resolution;
    const top = frame.y * resolution;
    const right = (frame.x + frame.width) * resolution;
    const bottom = (frame.y + frame.height) * resolution;
    for (let y = top; y < bottom; y += limit) {
      for (let x = left; x < right; x += limit) {
        const w = Math.min(limit, right - x);
        const h = Math.min(limit, bottom - y);
        const canvas = document.createElement("canvas");
        canvas.width = Math.ceil(w);
        canvas.height = Math.ceil(h);
        const context = canvas.getContext("2d");
        if (!context) throw new Error("Cannot create oversized texture frame canvas");
        nativeDrawImage.call(context, source, x, y, w, h, 0, 0, w, h);
        const croppedBase = new pixi.BaseTexture(canvas, base.scaleMode, resolution);
        croppedBase.premultipliedAlpha = base.premultipliedAlpha;
        const cropped = new pixi.Texture(
          croppedBase,
          new pixi.Rectangle(0, 0, w / resolution, h / resolution),
        );
        pieces.push({ texture: cropped, x, y, width: w, height: h });
      }
    }
    // Queued batches may still reference the old pieces until render returns.
    retirePieces(texture);
    frameCache.set(texture, { key, source, pieces });
    return pieces;
  }

  function installPixiRenderer(renderer) {
    const pixi = globalThis.PIXI;
    const batch = renderer && renderer.plugins && renderer.plugins.sprite;
    if (!pixi || !pixi.BaseTexture || !batch || typeof batch.render !== "function") return false;
    if (batch.render.__makerplayOversizedTextureSlicing) return true;
    const originalRender = batch.render;
    const wrapped = function (sprite) {
      const texture = sprite._texture;
      const base = texture && texture.baseTexture;
      const source = base && (base.source || (base.resource && base.resource.source));
      const limit = limits.get(renderer.gl) || maxTextureSize;
      if (!source || !(source instanceof HTMLImageElement) || !texture._uvs || !texture.valid) {
        return originalRender.apply(this, arguments);
      }
      const [width, height] = sourceSize(source);
      // Ordinary textures keep Pixi's original texture, geometry and packed UVs.
      if (width <= limit && height <= limit) return originalRender.apply(this, arguments);

      // Invert the original UV basis to place each crop in the original world
      // quad, including rotated/trimmed frames, without recomputing transforms.
      const uv = texture._uvs;
      const ux = uv.x1 - uv.x0;
      const uy = uv.y1 - uv.y0;
      const vx = uv.x3 - uv.x0;
      const vy = uv.y3 - uv.y0;
      const determinant = ux * vy - uy * vx;
      if (!determinant) throw new Error("Cannot split oversized texture with degenerate UVs");
      const vertices = sprite.vertexData;
      const pieces = renderPieces(pixi, texture, source, limit);
      for (const piece of pieces) {
        const proxy = Object.create(sprite);
        proxy._texture = piece.texture;
        proxy.vertexData = new Float32Array(8);
        const corners = [
          [piece.x, piece.y], [piece.x + piece.width, piece.y],
          [piece.x + piece.width, piece.y + piece.height], [piece.x, piece.y + piece.height],
        ];
        corners.forEach(([x, y], index) => {
          const du = x / width - uv.x0;
          const dv = y / height - uv.y0;
          const a = (du * vy - dv * vx) / determinant;
          const b = (dv * ux - du * uy) / determinant;
          proxy.vertexData[index * 2] =
            vertices[0] + a * (vertices[2] - vertices[0]) + b * (vertices[6] - vertices[0]);
          proxy.vertexData[index * 2 + 1] =
            vertices[1] + a * (vertices[3] - vertices[1]) + b * (vertices[7] - vertices[1]);
        });
        // The batch retains the sprite until flush. Never temporarily mutate
        // the game's sprite/texture or its already packed UV buffer.
        originalRender.call(this, proxy);
      }
    };
    wrapped.__makerplayOversizedTextureSlicing = true;
    batch.render = wrapped;
    console.info("makerplay.webgl.oversized_texture_sprite_adapter " + pixi.VERSION);
    return true;
  }

  function probeContext(gl) {
    if (!gl || limits.has(gl)) return;
    const limit = gl.getParameter(gl.MAX_TEXTURE_SIZE);
    if (!(limit > 0)) throw new Error("Cannot query maximum texture size");
    limits.set(gl, limit);
    maxTextureSize = limit;
    for (const name of ["texImage2D", "texSubImage2D"]) {
      const original = gl[name];
      if (typeof original !== "function") continue;
      gl[name] = function () {
        const source = arguments[arguments.length - 1];
        if (source instanceof HTMLImageElement) {
          const [width, height] = sourceSize(source);
          if ((width > limit || height > limit) && !warnedSources.has(source)) {
            warnedSources.add(source);
            console.error("makerplay.webgl.oversized_texture_unsupported_upload " +
              JSON.stringify({ width, height, limit, source: source.currentSrc || source.src }));
          }
        }
        // Repacking here would invalidate coordinates already queued by Pixi.
        return original.apply(this, arguments);
      };
    }
  }

  const originalGetContext = HTMLCanvasElement.prototype.getContext;
  HTMLCanvasElement.prototype.getContext = function (type) {
    const context = originalGetContext.apply(this, arguments);
    if (context && ["webgl", "experimental-webgl", "webgl2"].includes(type)) probeContext(context);
    return context;
  };

  function installPixiHooks() {
    const pixi = globalThis.PIXI;
    const prototype = pixi && pixi.WebGLRenderer && pixi.WebGLRenderer.prototype;
    if (!prototype || typeof prototype.render !== "function") return false;
    if (prototype.render.__makerplayOversizedTextureSlicing) return true;
    const originalDestroy = pixi.Texture.prototype.destroy;
    pixi.Texture.prototype.destroy = function () {
      retirePieces(this);
      return originalDestroy.apply(this, arguments);
    };
    const original = prototype.render;
    const wrapped = function () {
      probeContext(this.gl);
      installPixiRenderer(this);
      renderDepth++;
      try {
        return original.apply(this, arguments);
      } finally {
        renderDepth--;
        if (renderDepth === 0) {
          // Nested render-to-texture calls may still have queued references.
          for (const texture of retiredTextures) texture.destroy(true);
          retiredTextures.clear();
        }
      }
    };
    wrapped.__makerplayOversizedTextureSlicing = true;
    prototype.render = wrapped;
    return true;
  }

  const pixiTimer = setInterval(() => {
    if (installPixiHooks()) clearInterval(pixiTimer);
  }, 16);
  installPixiHooks();
})();
