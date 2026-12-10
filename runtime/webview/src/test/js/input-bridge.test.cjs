const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const assetPath = path.resolve(__dirname, "../../main/assets/runtime/bridges/input-bridge.js");
const assetSource = fs.readFileSync(assetPath, "utf8");
const shift = { a: 59, d: 16, k: "Shift", c: "ShiftLeft", l: 1 };
const letterL = { a: 40, d: 76, k: "l", c: "KeyL" };
const escape = { a: 111, d: 27, k: "Escape", c: "Escape" };

function loadBridge({ ready = true, installed = true } = {}) {
  const events = [];
  const listeners = {};
  const timers = [];
  const clearCalls = [];
  const input = {
    keyMapper: { 13: "ok", 16: "shift", 27: "escape", 38: "up", 76: "backlog" },
    clear(...args) {
      clearCalls.push({ receiver: this, args });
      this._currentState = {};
      this._previousState = {};
      this._latestButton = null;
      this._pressedTime = 0;
      this._virtualButton = null;
      return "cleared";
    },
    _pollGamepads() {},
    update() {
      this._pollGamepads();
      if (this._currentState[this._latestButton]) this._pressedTime++;
      else this._latestButton = null;
      for (const name in this._currentState) {
        if (this._currentState[name] && !this._previousState[name]) {
          this._latestButton = name;
          this._pressedTime = 0;
        }
        this._previousState[name] = this._currentState[name];
      }
    },
    isTriggered(name) {
      return this._latestButton === name && this._pressedTime === 0;
    },
  };
  input.clear();
  const sandbox = {
    Input: installed ? input : undefined,
    $gameVariables: ready ? { setValue() {} } : undefined,
    KeyboardEvent: class {
      constructor(type, options) {
        this.type = type;
        Object.assign(this, options);
      }
    },
    document: {
      documentElement: { clientWidth: 800, clientHeight: 600 },
      addEventListener() {},
      dispatchEvent(event) {
        events.push(event);
        const name = input.keyMapper[event.keyCode];
        if (name) input._currentState[name] = event.type === "keydown";
      },
    },
    addEventListener(type, handler) {
      listeners[type] = handler;
    },
    setInterval(handler) {
      timers.push(handler);
      return timers.length;
    },
    clearInterval() {},
  };
  vm.createContext(sandbox);
  vm.runInContext(assetSource, sandbox, { filename: assetPath });
  return {
    input,
    sandbox,
    events,
    listeners,
    timers,
    clearCalls,
    apply(actions = [], keys = [], pointers = []) {
      sandbox.__makerplayApplyInputSnapshot({ v: 1, actions, keys, pointers });
    },
  };
}

for (const [label, actions, keys, name] of [
  ["action-only Shift", ["shift"], [], "shift"],
  ["explicit Shift", [], [shift], "shift"],
  ["combined Shift", ["shift"], [shift], "shift"],
  ["literal L mapped by a plugin", [], [letterL], "backlog"],
]) {
  test(`${label} cannot retrigger after clear until released`, () => {
    const bridge = loadBridge();
    const { input, events, apply } = bridge;
    apply(actions, keys);
    input.update();
    assert.equal(input.isTriggered(name), true);

    input.clear();
    for (let frame = 0; frame < 12; frame++) {
      // Unrelated host snapshots and engine polls must both respect suppression.
      apply(actions, keys);
      input.update();
      assert.equal(input.isTriggered(name), false);
      assert.notEqual(input._currentState[name], true);
      if (frame === 5) input.clear();
    }
    assert.equal(events.filter(event => event.type === "keydown").length, 1);
    assert.equal(events.filter(event => event.type === "keyup").length, 1);

    apply();
    input.update();
    apply(actions, keys);
    input.update();
    assert.equal(input.isTriggered(name), true);
    assert.equal(events.filter(event => event.type === "keydown").length, 2);
  });
}

test("a backlog window toggles only once per host press", () => {
  const { input, apply } = loadBridge();
  let open = false;
  let toggles = 0;
  for (let press = 0; press < 2; press++) {
    apply(["shift"], [shift]);
    for (let frame = 0; frame < 10; frame++) {
      input.update();
      if (input.isTriggered("shift")) {
        open = !open;
        toggles++;
        input.clear();
      }
    }
    assert.equal(open, press === 0);
    assert.equal(toggles, press + 1);
    apply();
    input.update();
  }
});

test("ordinary holds keep pressed time without repeated keydown events", () => {
  const { input, apply, events } = loadBridge();
  apply(["shift"], [shift]);
  input.update();
  assert.equal(input.isTriggered("shift"), true);
  for (let frame = 1; frame <= 30; frame++) {
    input.update();
    assert.equal(input._currentState.shift, true);
    assert.equal(input._pressedTime, frame);
    assert.equal(input.isTriggered("shift"), false);
  }
  assert.equal(events.length, 1);
  apply();
  input.update();
  assert.equal(input._currentState.shift, false);
  assert.equal(events[1].type, "keyup");
});

test("new inputs work while a cleared key is still held", () => {
  const { input, apply } = loadBridge();
  apply(["shift"], [shift]);
  input.update();
  input.clear();
  apply(["shift", "up"], [shift]);
  input.update();
  assert.equal(input.isTriggered("up"), true);
  assert.notEqual(input._currentState.shift, true);
  apply(["shift"], [shift]);
  input.update();
  assert.equal(input.isTriggered("shift"), false);
});

test("cleared keys are rearmed independently on release", () => {
  const { input, apply } = loadBridge();
  apply(["shift"], [shift, letterL]);
  input.update();
  input.clear();
  apply(["shift"], [shift]);
  input.update();
  apply(["shift"], [shift, letterL]);
  input.update();
  assert.equal(input.isTriggered("backlog"), true);
  assert.notEqual(input._currentState.shift, true);
});

test("clear without a held key does not suppress the next press", () => {
  const { input, apply } = loadBridge();
  input.clear();
  apply(["shift"], [shift]);
  input.update();
  assert.equal(input.isTriggered("shift"), true);
});

test("Escape menu latch does not return after clear", () => {
  const { input, apply } = loadBridge();
  apply(["cancel"], [escape]);
  assert.equal(input._virtualButton, "escape");
  input.update();
  input.clear();
  input.update();
  assert.equal(input._virtualButton, null);
  assert.notEqual(input._currentState.cancel, true);
  assert.notEqual(input._currentState.escape, true);
  apply();
  input.update();
  apply(["cancel"], [escape]);
  assert.equal(input._virtualButton, "escape");
});

test("page blur releases suppressed keys so the next press works", () => {
  const { input, apply, listeners } = loadBridge();
  apply(["shift"], [shift]);
  input.update();
  input.clear();
  listeners.blur();
  input.update();
  apply(["shift"], [shift]);
  input.update();
  assert.equal(input.isTriggered("shift"), true);
});

test("queued boot input and delayed engine installation still work", () => {
  const { input, apply, sandbox, timers } = loadBridge({ ready: false, installed: false });
  apply(["shift"], [shift]);
  sandbox.Input = input;
  timers[0]();
  assert.notEqual(input._currentState.shift, true);
  sandbox.$gameVariables = { setValue() {} };
  input.update();
  assert.equal(input.isTriggered("shift"), true);
  input.clear();
  input.update();
  assert.equal(input.isTriggered("shift"), false);
});

test("clear forwards its receiver, arguments and return value", () => {
  const { input, clearCalls } = loadBridge();
  const receiver = {
    clear: input.clear,
  };
  assert.equal(receiver.clear("plugin", 42), "cleared");
  assert.equal(clearCalls.at(-1).receiver, receiver);
  assert.deepEqual(clearCalls.at(-1).args, ["plugin", 42]);
  assert.equal(receiver._latestButton, null);
  assert.deepEqual(receiver._currentState, {});
});
