package io.github.gdlbo.makerplay.runtime.webview

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Files

class OversizedTextureSlicingScriptTest {
    @Test
    fun `sprite frames keep pixels packed UVs and deferred geometry across texture splits`() {
        val source = runtimeAsset("oversized-texture-slicing.js")
        val harness = """
            const assert = require("node:assert/strict");
            class Image {
              constructor(width, height) { this.naturalWidth = width; this.naturalHeight = height; }
              pixel(x, y) { return y * this.naturalWidth + x; }
            }
            class Context2D {
              constructor(canvas) { this.canvas = canvas; }
              drawImage(source, sx, sy, sw, sh, dx, dy, dw, dh) {
                this.canvas.pixel = (x, y) => source.pixel(
                  Math.floor(sx + (x - dx) * sw / dw),
                  Math.floor(sy + (y - dy) * sh / dh));
              }
            }
            class GL {
              constructor() { this.calls = []; this.MAX_TEXTURE_SIZE = 3379; }
              getParameter(name) { assert.equal(name, this.MAX_TEXTURE_SIZE); return 8; }
              texImage2D(...args) { this.calls.push(args); }
            }
            class Canvas {
              getContext(type) { return type === "2d" ? new Context2D(this) : new GL(); }
            }
            class Rectangle {
              constructor(x, y, width, height) { Object.assign(this, { x, y, width, height }); }
            }
            class BaseTexture {
              constructor(source, scaleMode = 0, resolution = 1) {
                Object.assign(this, { source, scaleMode, resolution, premultipliedAlpha: true });
                this.width = (source.naturalWidth || source.width) / resolution;
                this.height = (source.naturalHeight || source.height) / resolution;
              }
            }
            class Texture {
              destroy() { this.destroyed = true; }
              constructor(baseTexture, frame) {
                Object.assign(this, { baseTexture, frame, valid: true, _updateID: 0 });
                const x = frame.x / baseTexture.width, y = frame.y / baseTexture.height;
                const r = (frame.x + frame.width) / baseTexture.width;
                const b = (frame.y + frame.height) / baseTexture.height;
                this._uvs = { x0: x, y0: y, x1: r, y1: y, x2: r, y2: b, x3: x, y3: b,
                  uvsUint32: new Uint32Array([1, 2, 3, 4]) };
              }
            }
            class Renderer {
              constructor(gl) {
                this.gl = gl;
                this.queued = [];
                this.plugins = { sprite: { render: sprite => this.queued.push(sprite) } };
              }
              render(sprite) { this.plugins.sprite.render(sprite); }
            }
            globalThis.HTMLImageElement = Image;
            globalThis.HTMLCanvasElement = Canvas;
            globalThis.CanvasRenderingContext2D = Context2D;
            globalThis.document = { createElement: () => new Canvas() };
            globalThis.setInterval = () => 1;
            globalThis.PIXI = { VERSION: "4.5.4", BaseTexture, Texture, Rectangle, WebGLRenderer: Renderer };
            $source

            const gl = new Canvas().getContext("webgl");
            const renderer = new Renderer(gl);
            const image = new Image(2, 12);
            const base = new BaseTexture(image);
            const frame = new Rectangle(0, 7, 2, 3);
            const texture = new Texture(base, frame);
            const sprite = { _texture: texture, vertexData: new Float32Array([10,20,14,20,14,26,10,26]),
              worldAlpha: 0.5, blendMode: 1, _tintRGB: 123 };
            renderer.render(sprite);
            const queued = renderer.queued[0];
            assert.notEqual(queued, sprite);
            assert.equal(sprite._texture, texture);
            assert.deepEqual(Array.from(queued.vertexData), Array.from(sprite.vertexData));
            const cropped = queued._texture.baseTexture.source;
            assert.equal(cropped.width, 2);
            assert.equal(cropped.height, 3);
            for (let y = 0; y < 3; y++) for (let x = 0; x < 2; x++)
              assert.equal(cropped.pixel(x, y), image.pixel(x, y + 7));
            assert.equal(queued._texture._uvs.y0, 0);
            assert.equal(queued._texture._uvs.y2, 1);
            assert.ok(queued._texture._uvs.uvsUint32 instanceof Uint32Array);
            assert.equal(queued.worldAlpha, 0.5);
            assert.equal(queued._tintRGB, 123);
            renderer.render(sprite);
            assert.equal(renderer.queued[1]._texture, queued._texture);
            texture.frame = new Rectangle(0, 1, 2, 3);
            texture._updateID++;
            renderer.render(sprite);
            assert.notEqual(renderer.queued[2]._texture, queued._texture);
            assert.equal(queued._texture.destroyed, true);
            assert.equal(cropped.pixel(0, 0), image.pixel(0, 7));

            const full = new Texture(base, new Rectangle(0, 0, 2, 12));
            renderer.queued.length = 0;
            renderer.render({ ...sprite, _texture: full,
              vertexData: new Float32Array([0,0,2,0,2,12,0,12]) });
            assert.equal(renderer.queued.length, 2);
            assert.deepEqual(Array.from(renderer.queued[0].vertexData), [0,0,2,0,2,8,0,8]);
            assert.deepEqual(Array.from(renderer.queued[1].vertexData), [0,8,2,8,2,12,0,12]);
            assert.equal(renderer.queued[1]._texture.baseTexture.source.pixel(1, 3), image.pixel(1, 11));

            const rotated = new Texture(base, new Rectangle(0, 8, 2, 4));
            Object.assign(rotated._uvs, { x0: 1, y0: 8/12, x1: 1, y1: 1,
              x2: 0, y2: 1, x3: 0, y3: 8/12 });
            renderer.queued.length = 0;
            renderer.render({ ...sprite, _texture: rotated,
              vertexData: new Float32Array([0,0,4,0,4,2,0,2]) });
            assert.deepEqual(Array.from(renderer.queued[0].vertexData), [0,2,0,0,4,0,4,2]);

            const hiDpi = new Texture(new BaseTexture(image, 1, 2), new Rectangle(0, 4, 1, 2));
            renderer.render({ ...sprite, _texture: hiDpi });
            assert.equal(renderer.queued.at(-1)._texture.baseTexture.resolution, 2);
            assert.equal(renderer.queued.at(-1)._texture.baseTexture.scaleMode, 1);
            assert.equal(renderer.queued.at(-1)._texture.baseTexture.source.pixel(1, 3), image.pixel(1, 11));

            const small = new Texture(new BaseTexture(new Image(2, 2)), new Rectangle(0,0,2,2));
            const ordinary = { ...sprite, _texture: small };
            renderer.render(ordinary);
            assert.equal(renderer.queued.at(-1), ordinary);
            const another = new Renderer(new Canvas().getContext("webgl2"));
            another.render(sprite);
            assert.notEqual(another.queued[0], sprite);
            gl.texImage2D(1, 0, 2, 3, 4, image);
            assert.equal(gl.calls.at(-1)[5], image);
            assert.equal(image.naturalHeight, 12);
        """.trimIndent()
        val scriptFile = Files.createTempFile("oversized-texture-slicing", ".js")
        try {
            Files.write(scriptFile, harness.toByteArray(Charsets.UTF_8))
            val process = ProcessBuilder("node", scriptFile.toString())
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(output, 0, process.waitFor())
        } finally {
            Files.deleteIfExists(scriptFile)
        }
    }
}
