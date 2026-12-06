import adminHtml from "./admin.html";
import defaultImage from "./default.jpg";

const MAX_UPLOAD_BYTES = 4 * 1024 * 1024;
const MAX_FRAME_BYTES = 640 * 1024;
const MAX_SHELL_OUTPUT = 32 * 1024;
const SCREEN_INPUT_TTL_MS = 4000;
const SESSION_TTL_MS = 7 * 24 * 60 * 60 * 1000;
const STATE_KEY = "state";
const IMAGE_PREFIX = "img:";
const DEVICE_APPS_KEY = "device:apps";
const COOKIE_NAME = "mico_session";
const PUBLIC_ORIGIN_FALLBACK = "https://mico.yao0514.top";
const POLL_WAIT_MS = 20000;

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const path = url.pathname;

    try {
      if (path === "/screen.jpg") {
        return await serveScreenImage(request, env, url);
      }
      if (path === "/device.json") {
        return await serveDeviceConfig(request, env, url);
      }
      if (path === "/" || path === "/admin") {
        return adminPage();
      }
      if (path.startsWith("/api/")) {
        return await handleApi(request, env, url);
      }
      return new Response("Not Found", { status: 404 });
    } catch (err) {
      console.error("unhandled error", err);
      return json({ error: "服务器内部错误，请稍后重试" }, 500);
    }
  },
};

/* ---------------------------------- Durable Object ---------------------------------- */

/**
 * One hub per deployment. Holds the latest device config in storage and keeps
 * pending long-poll requests open until a new config / shell command arrives.
 * This is what turns the old 30s polling into near-real-time push.
 *
 * DeviceHub2 is the active class; DeviceHub is kept as a compatible subclass so
 * existing object namespaces keep deploying cleanly. New sequences use
 * timestamps so a re-created hub never emits ids older than the device's
 * persisted "since" value.
 */
export class DeviceHub2 {
  constructor(state, env) {
    this.state = state;
    this.env = env;
    this.config = null;
    this.pending = [];
    this.results = [];
    this.shellSeq = 0;
    this.waiters = new Set();
    this.screen = {
      active: false,
      frame: null,
      frameAt: 0,
      width: 0,
      height: 0,
      seq: 0,
      inputs: [],
    };
    this.screenWaiters = new Set();
    this.ready = this.load();
  }

  async load() {
    try {
      const stored = await this.state.storage.get([
        "config",
        "pending",
        "results",
        "shellSeq",
      ]);
      this.config = stored.get("config") || null;
      this.pending = stored.get("pending") || [];
      this.results = stored.get("results") || [];
      this.shellSeq = stored.get("shellSeq") || 0;
    } catch (err) {
      console.error("hub load failed", err);
    }
  }

  async ensureConfig() {
    if (this.config) return;
    try {
      const raw = await this.env.SCREEN_KV.get(STATE_KEY, "json");
      const state = normalizeState(raw);
      this.config = buildDeviceConfig(state, publicOrigin(this.env));
      this.screen.active = Boolean(this.config.screenActive);
      await this.state.storage.put("config", this.config);
    } catch (err) {
      console.error("hub init failed", err);
    }
  }

  async fetch(request) {
    await this.ready;
    await this.ensureConfig();

    const url = new URL(request.url);
    const path = url.pathname;

    if (path === "/latest" && request.method === "GET") {
      return json({ config: this.config });
    }

    if (path === "/push" && request.method === "POST") {
      const body = await request.json().catch(() => null);
      if (body && body.config) {
        this.config = body.config;
        const active = Boolean(this.config.screenActive);
        if (active !== this.screen.active) {
          this.screen.active = active;
          this.screen.inputs = [];
        } else {
          this.screen.active = active;
        }
        await this.state.storage.put("config", this.config);
        this.notifyWaiters();
        this.notifyScreenWaiters();
      }
      return json({ ok: true });
    }

    if (path === "/poll" && request.method === "GET") {
      const since = Number(url.searchParams.get("since") || 0);
      const shellSince = Number(url.searchParams.get("shellSince") || 0);
      if (!this.config) {
        return json({ rev: 0, config: null, shells: [], shellSeq: this.shellSeq });
      }
      const immediate = this.pollData(since, shellSince);
      if (immediate) {
        return json(immediate);
      }
      const data = await this.waitForChange(since, shellSince);
      if (!data) {
        return new Response(null, { status: 204 });
      }
      return json(data);
    }

    if (path === "/shell" && request.method === "POST") {
      const body = await request.json().catch(() => null);
      const cmd = body && typeof body.cmd === "string" ? body.cmd.trim() : "";
      if (!cmd) return json({ ok: false, error: "命令为空" }, 400);
      const id =
        body.id ||
        crypto.randomUUID().replace(/-/g, "").slice(0, 16);
      this.shellSeq = Math.max(this.shellSeq + 1, Date.now());
      const item = {
        id,
        cmd: cmd.slice(0, 2000),
        seq: this.shellSeq,
        createdAt: new Date().toISOString(),
      };
      this.pending.push(item);
      this.pending = this.pending.slice(-20);
      await this.state.storage.put({
        pending: this.pending,
        shellSeq: this.shellSeq,
      });
      this.notifyWaiters();
      return json({ ok: true, id });
    }

    if (path === "/shell-result" && request.method === "POST") {
      const body = await request.json().catch(() => null);
      if (!body || typeof body.id !== "string") {
        return json({ ok: false, error: "参数错误" }, 400);
      }
      const index = this.pending.findIndex((item) => item.id === body.id);
      const job = index >= 0 ? this.pending[index] : { id: body.id, cmd: "" };
      if (index >= 0) this.pending.splice(index, 1);
      const result = {
        id: body.id,
        cmd: job.cmd || "",
        code: Number(body.code) || 0,
        output: String(body.output || "").slice(0, MAX_SHELL_OUTPUT),
        finishedAt: new Date().toISOString(),
      };
      this.results.push(result);
      this.results = this.results.slice(-20);
      await this.state.storage.put({
        pending: this.pending,
        results: this.results,
      });
      return json({ ok: true });
    }

    if (path === "/shell-list" && request.method === "GET") {
      return json({ pending: this.pending, results: this.results });
    }

    if (path === "/shell-result-get" && request.method === "GET") {
      const id = url.searchParams.get("id") || "";
      const result = this.results.find((item) => item.id === id) || null;
      return json({ result });
    }

    if (path === "/frame" && request.method === "POST") {
      const width = Number(url.searchParams.get("w")) || 0;
      const height = Number(url.searchParams.get("h")) || 0;
      const body = await request.arrayBuffer().catch(() => null);
      if (!body || body.byteLength === 0 || body.byteLength > MAX_FRAME_BYTES) {
        return json({ ok: false, error: "帧数据不合法" }, 413);
      }
      this.screen.frame = body;
      this.screen.frameAt = Date.now();
      this.screen.width = width;
      this.screen.height = height;
      return json({ ok: true });
    }

    if (path === "/frame" && request.method === "GET") {
      if (!this.screen.frame) return new Response("Not Found", { status: 404 });
      return new Response(this.screen.frame, {
        status: 200,
        headers: {
          "Content-Type": "image/jpeg",
          "Cache-Control": "no-store, max-age=0",
          "X-Screen-Width": String(this.screen.width || 0),
          "X-Screen-Height": String(this.screen.height || 0),
          "X-Screen-At": String(this.screen.frameAt || 0),
        },
      });
    }

    if (path === "/screen-input" && request.method === "POST") {
      const body = await request.json().catch(() => null);
      if (!body || typeof body.type !== "string") {
        return json({ ok: false, error: "参数错误" }, 400);
      }
      this.screen.seq = Math.max(this.screen.seq + 1, Date.now());
      const item = {
        type: body.type,
        x: Number(body.x) || 0,
        y: Number(body.y) || 0,
        x2: Number(body.x2) || 0,
        y2: Number(body.y2) || 0,
        duration: Number(body.duration) || 0,
        key: Number(body.key) || 0,
        seq: this.screen.seq,
        at: Date.now(),
      };
      this.screen.inputs.push(item);
      if (this.screen.inputs.length > 30) {
        this.screen.inputs = this.screen.inputs.slice(-30);
      }
      this.notifyScreenWaiters();
      return json({ ok: true, seq: item.seq });
    }

    if (path === "/screen-poll" && request.method === "GET") {
      const since = Number(url.searchParams.get("since") || 0);
      const immediate = this.screenPollData(since);
      if (immediate) return json(immediate);
      const data = await this.waitForScreen(since);
      if (!data) return new Response(null, { status: 204 });
      return json(data);
    }

    return json({ error: "Not Found" }, 404);
  }

  pollData(since, shellSince) {
    if (!this.config) return null;
    const shells = this.pending
      .filter((item) => item.seq > shellSince)
      .map((item) => ({ id: item.id, cmd: item.cmd, seq: item.seq }));
    if (this.config.rev !== since || shells.length > 0) {
      return {
        rev: this.config.rev,
        config: this.config,
        shells,
        shellSeq: this.shellSeq,
      };
    }
    return null;
  }

  waitForChange(since, shellSince) {
    return new Promise((resolve) => {
      const waiter = { since, shellSince, resolve, timer: null };
      waiter.timer = setTimeout(() => {
        this.waiters.delete(waiter);
        resolve(null);
      }, POLL_WAIT_MS);
      this.waiters.add(waiter);
    });
  }

  notifyWaiters() {
    for (const waiter of Array.from(this.waiters)) {
      const data = this.pollData(waiter.since, waiter.shellSince);
      if (!data) continue;
      clearTimeout(waiter.timer);
      this.waiters.delete(waiter);
      waiter.resolve(data);
    }
  }

  screenPollData(since) {
    if (!this.screen.active) {
      return { active: false, seq: this.screen.seq, inputs: [] };
    }
    const now = Date.now();
    this.screen.inputs = this.screen.inputs.filter(
      (item) => now - item.at <= SCREEN_INPUT_TTL_MS,
    );
    const inputs = this.screen.inputs
      .filter((item) => item.seq > since)
      .map((item) => ({
        type: item.type,
        x: item.x,
        y: item.y,
        x2: item.x2,
        y2: item.y2,
        duration: item.duration,
        key: item.key,
        seq: item.seq,
      }));
    if (inputs.length > 0) {
      return { active: true, seq: this.screen.seq, inputs };
    }
    return null;
  }

  waitForScreen(since) {
    return new Promise((resolve) => {
      const waiter = { since, resolve, timer: null };
      waiter.timer = setTimeout(() => {
        this.screenWaiters.delete(waiter);
        resolve(null);
      }, POLL_WAIT_MS);
      this.screenWaiters.add(waiter);
    });
  }

  notifyScreenWaiters() {
    for (const waiter of Array.from(this.screenWaiters)) {
      const data = this.screenPollData(waiter.since);
      if (!data) continue;
      clearTimeout(waiter.timer);
      this.screenWaiters.delete(waiter);
      waiter.resolve(data);
    }
  }
}

export class DeviceHub extends DeviceHub2 {}

/* ---------------------------------- 图片接口 ---------------------------------- */

async function serveScreenImage(request, env, url) {
  if (request.method !== "GET" && request.method !== "HEAD") {
    return methodNotAllowed("GET, HEAD");
  }

  const state = await loadState(env);
  const requestedId = url.searchParams.get("id");
  const picked = requestedId
    ? state.images.find((img) => img.id === requestedId)
    : pickImage(state);
  let body = null;
  let type = "image/jpeg";

  if (picked) {
    const stored = await env.SCREEN_KV.get(IMAGE_PREFIX + picked.id, "arrayBuffer");
    if (stored) {
      body = stored;
      type = picked.type;
    }
  }

  if (!body) {
    body = defaultImage;
    type = "image/jpeg";
  }

  const headers = {
    "Content-Type": type,
    "Content-Length": String(body.byteLength),
    "Cache-Control": "no-store, max-age=0",
    "X-Content-Type-Options": "nosniff",
  };

  return new Response(request.method === "HEAD" ? null : body, {
    status: 200,
    headers,
  });
}

function pickImage(state) {
  if (!state.images.length) return null;
  if (state.mode === "fixed") {
    return (
      state.images.find((img) => img.id === state.activeId) || state.images[0]
    );
  }
  return state.images[Math.floor(Math.random() * state.images.length)];
}

/* ---------------------------------- 设备配置 ---------------------------------- */

function publicOrigin(env) {
  const value = env.PUBLIC_ORIGIN || PUBLIC_ORIGIN_FALLBACK;
  return String(value).replace(/\/+$/, "");
}

function buildDeviceConfig(state, origin) {
  const rev = state.rev || 1;
  const enabled = state.screensaverEnabled !== false;
  const images = enabled
    ? state.images.map((img) => ({
        url: `${origin}/screen.jpg?id=${encodeURIComponent(img.id)}&v=${rev}`,
        title: img.title || "",
        subtitle: img.subtitle || "",
        link: img.link || "",
      }))
    : [];
  const urls = images.map((img) => img.url);
  const hasText =
    enabled &&
    (Boolean(state.title || state.subtitle) ||
      images.some((img) => Boolean(img.title || img.subtitle)));

  return {
    enabled,
    renderMode: state.renderMode === "overlay" ? "overlay" : "inject",
    urls,
    images,
    title: enabled ? state.title || "" : "",
    subtitle: enabled ? state.subtitle || "" : "",
    link: enabled ? state.link || "" : "",
    hasText,
    mode: state.mode,
    rev,
    hiddenApps: state.hiddenApps || [],
    appsRev: state.appsRev || 0,
    screenActive: state.screenActive === true,
    pushedAt: new Date().toISOString(),
  };
}

async function serveDeviceConfig(request, env) {
  if (request.method !== "GET" && request.method !== "HEAD") {
    return methodNotAllowed("GET, HEAD");
  }

  let payload = null;
  if (env.DEVICE_HUB) {
    try {
      const res = await hubStub(env).fetch("https://hub/latest");
      if (res.ok) {
        const data = await res.json();
        if (data && data.config) payload = JSON.stringify(data.config);
      }
    } catch (err) {
      console.error("device.json hub read failed", err);
    }
  }
  if (!payload) {
    const state = await loadState(env);
    payload = JSON.stringify(
      buildDeviceConfig(state, new URL(request.url).origin),
    );
  }

  return new Response(request.method === "HEAD" ? null : payload, {
    status: 200,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store, max-age=0",
      "X-Content-Type-Options": "nosniff",
      "Access-Control-Allow-Origin": "*",
    },
  });
}

function hubStub(env) {
  const id = env.DEVICE_HUB.idFromName("primary");
  return env.DEVICE_HUB.get(id);
}

async function pushConfig(env, state) {
  if (!env.DEVICE_HUB) return;
  try {
    const config = buildDeviceConfig(state, publicOrigin(env));
    await hubStub(env).fetch("https://hub/push", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ config }),
    });
  } catch (err) {
    console.error("push config failed", err);
  }
}

async function servePoll(request, env, url) {
  if (request.method !== "GET") return methodNotAllowed("GET");
  if (!env.DEVICE_HUB) {
    return new Response(null, { status: 204 });
  }
  const target = new URL("https://hub/poll");
  target.searchParams.set("since", url.searchParams.get("since") || "0");
  target.searchParams.set(
    "shellSince",
    url.searchParams.get("shellSince") || "0",
  );
  const res = await hubStub(env).fetch(target.toString());
  return new Response(res.body, {
    status: res.status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store, max-age=0",
      "X-Content-Type-Options": "nosniff",
    },
  });
}

/* ---------------------------------- API 路由 ---------------------------------- */

async function handleApi(request, env, url) {
  const path = url.pathname;

  if (path === "/api/poll") {
    return servePoll(request, env, url);
  }
  if (path === "/api/shell-result" && request.method === "POST") {
    return handleDeviceShellResult(request, env);
  }
  if (path === "/api/device/apps" && request.method === "POST") {
    return handleDeviceApps(request, env);
  }

  if (path === "/api/screen/frame" && request.method === "POST") {
    return handleDeviceFrame(request, env);
  }
  if (path === "/api/screen/poll" && request.method === "GET") {
    return handleDeviceScreenPoll(request, env, url);
  }

  if (path === "/api/login" && request.method === "POST") {
    return handleLogin(request, env);
  }
  if (path === "/api/logout" && request.method === "POST") {
    return handleLogout(request);
  }

  if (!(await isLoggedIn(request, env))) {
    return json({ error: "未登录或登录已过期" }, 401);
  }

  if (path === "/api/state" && request.method === "GET") {
    const state = await loadState(env);
    return json({
      images: state.images,
      mode: state.mode,
      activeId: state.activeId,
      maxUploadBytes: MAX_UPLOAD_BYTES,
      title: state.title,
      subtitle: state.subtitle,
      link: state.link,
      rev: state.rev,
      screensaverEnabled: state.screensaverEnabled,
      renderMode: state.renderMode,
      hiddenApps: state.hiddenApps,
      appsRev: state.appsRev,
      screenActive: state.screenActive === true,
      shellAvailable: Boolean(env.SHELL_PASSWORD),
    });
  }

  if (path === "/api/text" && request.method === "POST") {
    return handleText(request, env);
  }

  if (path === "/api/image-text" && request.method === "POST") {
    return handleImageText(request, env);
  }

  if (path === "/api/screen.jpg" && request.method === "GET") {
    return handleLiveFrame(request, env);
  }

  if (path === "/api/screen/active" && request.method === "POST") {
    return handleScreenActive(request, env);
  }

  if (path === "/api/screen/input" && request.method === "POST") {
    return handleScreenInput(request, env);
  }

  if (path === "/api/screen" && request.method === "POST") {
    return handleScreen(request, env);
  }

  if (path === "/api/upload" && request.method === "POST") {
    return handleUpload(request, env);
  }

  if (path === "/api/activate" && request.method === "POST") {
    return handleActivate(request, env);
  }

  if (path === "/api/mode" && request.method === "POST") {
    return handleMode(request, env);
  }

  if (path === "/api/apps" && request.method === "GET") {
    return handleAppsList(request, env);
  }

  if (path === "/api/apps/hidden" && request.method === "POST") {
    return handleAppsHidden(request, env);
  }

  if (path === "/api/apps/request" && request.method === "POST") {
    return handleAppsRequest(request, env);
  }

  if (path === "/api/apps/launch" && request.method === "POST") {
    return handleAppLaunch(request, env);
  }

  if (path === "/api/shell" && request.method === "POST") {
    return handleShellSubmit(request, env);
  }

  if (path === "/api/shell/list" && request.method === "GET") {
    return handleShellList(request, env);
  }

  if (path === "/api/shell/result" && request.method === "GET") {
    return handleShellResultGet(request, env);
  }

  const fileMatch = path.match(/^\/api\/images\/([a-f0-9]{8,32})\/file$/);
  if (fileMatch && request.method === "GET") {
    return handleImageFile(env, fileMatch[1]);
  }

  const imageMatch = path.match(/^\/api\/images\/([a-f0-9]{8,32})$/);
  if (imageMatch && request.method === "DELETE") {
    return handleDelete(env, imageMatch[1]);
  }

  return json({ error: "接口不存在" }, 404);
}

async function handleLogin(request, env) {
  if (!env.ADMIN_PASSWORD) {
    return json(
      { error: "服务端未配置 ADMIN_PASSWORD，请先运行 wrangler secret put ADMIN_PASSWORD" },
      503,
    );
  }

  let body;
  try {
    body = await request.json();
  } catch {
    return json({ error: "请求格式错误" }, 400);
  }

  const input = typeof body?.password === "string" ? body.password : "";
  const [inputHash, expectedHash] = await Promise.all([
    sha256Hex(input),
    sha256Hex(env.ADMIN_PASSWORD),
  ]);

  if (!safeEqual(inputHash, expectedHash)) {
    return json({ error: "密码错误" }, 401);
  }

  const expires = Date.now() + SESSION_TTL_MS;
  const signature = await hmacHex(env.ADMIN_PASSWORD, `session:${expires}`);
  const secure = new URL(request.url).protocol === "https:" ? "; Secure" : "";

  return new Response(JSON.stringify({ ok: true }), {
    status: 200,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Set-Cookie": `${COOKIE_NAME}=${expires}.${signature}; Path=/; HttpOnly; SameSite=Strict; Max-Age=${Math.floor(SESSION_TTL_MS / 1000)}${secure}`,
    },
  });
}

function handleLogout(request) {
  const secure = new URL(request.url).protocol === "https:" ? "; Secure" : "";
  return new Response(JSON.stringify({ ok: true }), {
    status: 200,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Set-Cookie": `${COOKIE_NAME}=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0${secure}`,
    },
  });
}

async function handleUpload(request, env) {
  let form;
  try {
    form = await request.formData();
  } catch {
    return json({ error: "请求格式错误" }, 400);
  }

  const file = form.get("file");
  if (!(file instanceof File)) {
    return json({ error: "缺少图片文件" }, 400);
  }
  if (file.size === 0) {
    return json({ error: "图片为空文件" }, 400);
  }
  if (file.size > MAX_UPLOAD_BYTES) {
    return json(
      { error: `图片超过 ${Math.floor(MAX_UPLOAD_BYTES / 1024 / 1024)} MB 限制` },
      413,
    );
  }

  const buffer = await file.arrayBuffer();
  const type = sniffImageType(new Uint8Array(buffer));
  if (!type) {
    return json({ error: "仅支持 JPEG / PNG / WebP 图片" }, 415);
  }

  const id = crypto.randomUUID().replace(/-/g, "").slice(0, 16);
  const meta = {
    id,
    name: sanitizeName(file.name),
    type,
    size: buffer.byteLength,
    createdAt: new Date().toISOString(),
    title: "",
    subtitle: "",
    link: "",
  };

  const state = await loadState(env);
  await env.SCREEN_KV.put(IMAGE_PREFIX + id, buffer);
  state.images.unshift(meta);
  if (!state.activeId) state.activeId = id;
  await saveState(env, state);

  return json({ ok: true, image: meta });
}

async function handleActivate(request, env) {
  const body = await readJson(request);
  if (!body) return json({ error: "请求格式错误" }, 400);

  const state = await loadState(env);
  if (!state.images.some((img) => img.id === body.id)) {
    return json({ error: "图片不存在" }, 404);
  }

  state.mode = "fixed";
  state.activeId = body.id;
  await saveState(env, state);

  return json({ ok: true, mode: state.mode, activeId: state.activeId });
}

async function handleMode(request, env) {
  const body = await readJson(request);
  if (!body) return json({ error: "请求格式错误" }, 400);
  if (body.mode !== "random" && body.mode !== "fixed") {
    return json({ error: "未知模式" }, 400);
  }

  const state = await loadState(env);
  state.mode = body.mode;
  if (
    state.mode === "fixed" &&
    !state.images.some((img) => img.id === state.activeId)
  ) {
    state.activeId = state.images[0]?.id ?? null;
  }
  await saveState(env, state);

  return json({ ok: true, mode: state.mode, activeId: state.activeId });
}

async function handleScreen(request, env) {
  const body = await readJson(request);
  if (!body || typeof body.enabled !== "boolean") {
    return json({ error: "请求格式错误" }, 400);
  }

  const state = await loadState(env);
  state.screensaverEnabled = body.enabled;
  if (body.renderMode === "inject" || body.renderMode === "overlay") {
    state.renderMode = body.renderMode;
  }
  await saveState(env, state);

  return json({
    ok: true,
    enabled: state.screensaverEnabled,
    renderMode: state.renderMode,
    rev: state.rev,
  });
}

async function handleImageText(request, env) {
  const body = await readJson(request);
  if (!body || typeof body.id !== "string") {
    return json({ error: "请求格式错误" }, 400);
  }

  const state = await loadState(env);
  const image = state.images.find((img) => img.id === body.id);
  if (!image) return json({ error: "图片不存在" }, 404);

  image.title = cleanText(body.title, 80);
  image.subtitle = cleanText(body.subtitle, 160);
  image.link = cleanLink(body.link);
  await saveState(env, state);

  return json({ ok: true, image });
}

async function handleText(request, env) {
  const body = await readJson(request);
  if (!body) return json({ error: "请求格式错误" }, 400);

  const state = await loadState(env);
  state.title = cleanText(body.title, 80);
  state.subtitle = cleanText(body.subtitle, 160);
  state.link = cleanLink(body.link);
  await saveState(env, state);

  return json({
    ok: true,
    title: state.title,
    subtitle: state.subtitle,
    link: state.link,
    rev: state.rev,
  });
}

async function handleAppsList(request, env) {
  const state = await loadState(env);
  const stored = await env.SCREEN_KV.get(DEVICE_APPS_KEY, "json");
  return json({
    apps: stored?.apps || [],
    updatedAt: stored?.updatedAt || null,
    hiddenApps: state.hiddenApps,
    appsRev: state.appsRev,
  });
}

async function handleAppsHidden(request, env) {
  const body = await readJson(request);
  if (!body || !Array.isArray(body.hidden)) {
    return json({ error: "请求格式错误" }, 400);
  }
  const state = await loadState(env);
  state.hiddenApps = body.hidden
    .filter((value) => typeof value === "string")
    .map((value) => value.trim().slice(0, 120))
    .filter((value) => /^[A-Za-z0-9_.]+$/.test(value))
    .slice(0, 200);
  await saveState(env, state);
  return json({ ok: true, hiddenApps: state.hiddenApps });
}

async function handleAppsRequest(request, env) {
  const state = await loadState(env);
  state.appsRev = (Number(state.appsRev) || 0) + 1;
  await saveState(env, state);
  return json({ ok: true, appsRev: state.appsRev });
}

async function handleAppLaunch(request, env) {
  const check = await checkShellPassword(request, env);
  if (!check.ok) return json({ error: check.error }, check.status);

  const body = await readJson(request);
  const pkg = typeof body?.id === "string" ? body.id.trim() : "";
  if (!/^[A-Za-z0-9_.]+$/.test(pkg)) {
    return json({ error: "包名不合法" }, 400);
  }
  const cmd = `monkey -p ${pkg} -c android.intent.category.LAUNCHER 1`;
  return enqueueShell(env, cmd);
}

async function handleShellSubmit(request, env) {
  const check = await checkShellPassword(request, env);
  if (!check.ok) return json({ error: check.error }, check.status);

  const body = await readJson(request);
  const cmd = typeof body?.cmd === "string" ? body.cmd.trim() : "";
  if (!cmd) return json({ error: "命令为空" }, 400);
  if (cmd.length > 2000) return json({ error: "命令过长" }, 400);
  return enqueueShell(env, cmd);
}

async function enqueueShell(env, cmd) {
  if (!env.DEVICE_HUB) {
    return json({ error: "实时通道未配置，请部署 Durable Object" }, 503);
  }
  const res = await hubStub(env).fetch("https://hub/shell", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ cmd }),
  });
  const data = await res.json().catch(() => ({}));
  return json({ ok: true, id: data.id || null });
}

async function handleShellList(request, env) {
  const check = await checkShellPassword(request, env);
  if (!check.ok) return json({ error: check.error }, check.status);
  if (!env.DEVICE_HUB) return json({ pending: [], results: [] });

  const res = await hubStub(env).fetch("https://hub/shell-list");
  const data = await res.json().catch(() => ({ pending: [], results: [] }));
  return json(data);
}

async function handleShellResultGet(request, env) {
  const check = await checkShellPassword(request, env);
  if (!check.ok) return json({ error: check.error }, check.status);
  if (!env.DEVICE_HUB) return json({ result: null });

  const id = new URL(request.url).searchParams.get("id") || "";
  const res = await hubStub(env).fetch(
    `https://hub/shell-result-get?id=${encodeURIComponent(id)}`,
  );
  const data = await res.json().catch(() => ({ result: null }));
  return json(data);
}

async function handleDeviceShellResult(request, env) {
  if (!env.DEVICE_HUB) return json({ error: "未配置" }, 503);
  const body = await readJson(request);
  if (!body || typeof body.id !== "string") {
    return json({ error: "参数错误" }, 400);
  }
  await hubStub(env).fetch("https://hub/shell-result", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      id: body.id.slice(0, 64),
      code: Number(body.code) || 0,
      output: String(body.output || "").slice(0, MAX_SHELL_OUTPUT),
    }),
  });
  return json({ ok: true });
}

async function handleDeviceFrame(request, env) {
  if (!env.DEVICE_HUB) return json({ error: "实时通道未配置" }, 503);
  const length = Number(request.headers.get("Content-Length") || 0);
  if (length > MAX_FRAME_BYTES) {
    return json({ error: "帧过大" }, 413);
  }
  const type = (request.headers.get("Content-Type") || "").toLowerCase();
  if (!type.startsWith("image/jpeg") && !type.startsWith("image/jpg")) {
    return json({ error: "仅支持 JPEG 帧" }, 415);
  }
  const body = await request.arrayBuffer().catch(() => null);
  if (!body || body.byteLength === 0 || body.byteLength > MAX_FRAME_BYTES) {
    return json({ error: "帧数据不合法" }, 413);
  }
  const width = Math.max(0, Math.min(4096, Number(request.headers.get("X-Screen-Width")) || 0));
  const height = Math.max(0, Math.min(4096, Number(request.headers.get("X-Screen-Height")) || 0));
  await hubStub(env).fetch(`https://hub/frame?w=${width}&h=${height}`, {
    method: "POST",
    headers: { "Content-Type": "image/jpeg" },
    body,
  });
  return json({ ok: true });
}

async function handleLiveFrame(request, env) {
  if (!env.DEVICE_HUB) return new Response("Not Found", { status: 404 });
  const res = await hubStub(env).fetch("https://hub/frame");
  if (!res.ok) return new Response("No Frame", { status: 404 });
  return new Response(res.body, {
    status: 200,
    headers: {
      "Content-Type": "image/jpeg",
      "Cache-Control": "no-store, max-age=0",
      "X-Content-Type-Options": "nosniff",
      "X-Screen-Width": res.headers.get("X-Screen-Width") || "0",
      "X-Screen-Height": res.headers.get("X-Screen-Height") || "0",
      "X-Screen-At": res.headers.get("X-Screen-At") || "0",
    },
  });
}

async function handleScreenActive(request, env) {
  const body = await readJson(request);
  if (!body || typeof body.active !== "boolean") {
    return json({ error: "请求格式错误" }, 400);
  }
  const state = await loadState(env);
  state.screenActive = body.active;
  await saveState(env, state);
  return json({ ok: true, active: state.screenActive });
}

async function handleScreenInput(request, env) {
  if (!env.DEVICE_HUB) return json({ error: "实时通道未配置" }, 503);
  const body = await readJson(request);
  if (!body || typeof body.type !== "string") {
    return json({ error: "请求格式错误" }, 400);
  }

  const norm = (value) => Math.max(0, Math.min(1, Number(value) || 0));
  const payload = { type: body.type };
  if (body.type === "tap") {
    payload.x = norm(body.x);
    payload.y = norm(body.y);
  } else if (body.type === "swipe") {
    payload.x = norm(body.x);
    payload.y = norm(body.y);
    payload.x2 = norm(body.x2);
    payload.y2 = norm(body.y2);
    payload.duration = Math.max(50, Math.min(1500, Number(body.duration) || 300));
  } else if (body.type === "key") {
    const allowed = [3, 4, 24, 25, 26, 187];
    const key = Number(body.key);
    if (!allowed.includes(key)) {
      return json({ error: "不支持的按键" }, 400);
    }
    payload.key = key;
  } else {
    return json({ error: "不支持的操作" }, 400);
  }

  const res = await hubStub(env).fetch("https://hub/screen-input", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(payload),
  });
  const data = await res.json().catch(() => ({}));
  return json({ ok: true, seq: data.seq || 0 });
}

async function handleDeviceScreenPoll(request, env, url) {
  if (!env.DEVICE_HUB) return new Response(null, { status: 204 });
  const target = new URL("https://hub/screen-poll");
  target.searchParams.set("since", url.searchParams.get("since") || "0");
  const res = await hubStub(env).fetch(target.toString());
  return new Response(res.body, {
    status: res.status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store, max-age=0",
      "X-Content-Type-Options": "nosniff",
    },
  });
}

async function handleDeviceApps(request, env) {
  const body = await readJson(request);
  const apps = Array.isArray(body?.apps)
    ? body.apps
        .filter((item) => item && typeof item.pkg === "string")
        .slice(0, 500)
        .map((item) => ({
          pkg: item.pkg.slice(0, 120),
          label: String(item.label || "").slice(0, 80),
        }))
    : [];
  await env.SCREEN_KV.put(
    DEVICE_APPS_KEY,
    JSON.stringify({ apps, updatedAt: new Date().toISOString() }),
  );
  return json({ ok: true });
}

async function handleImageFile(env, id) {
  const state = await loadState(env);
  const meta = state.images.find((img) => img.id === id);
  if (!meta) return json({ error: "图片不存在" }, 404);

  const data = await env.SCREEN_KV.get(IMAGE_PREFIX + id, "arrayBuffer");
  if (!data) return json({ error: "图片数据已丢失" }, 404);

  return new Response(data, {
    headers: {
      "Content-Type": meta.type,
      "Content-Length": String(data.byteLength),
      "Cache-Control": "private, max-age=3600",
      "X-Content-Type-Options": "nosniff",
    },
  });
}

async function handleDelete(env, id) {
  const state = await loadState(env);
  if (!state.images.some((img) => img.id === id)) {
    return json({ error: "图片不存在" }, 404);
  }

  await env.SCREEN_KV.delete(IMAGE_PREFIX + id);
  state.images = state.images.filter((img) => img.id !== id);
  if (state.activeId === id) {
    state.activeId = state.images[0]?.id ?? null;
  }
  await saveState(env, state);

  return json({ ok: true, activeId: state.activeId });
}

/* ---------------------------------- 存储 ---------------------------------- */

function normalizeState(state) {
  if (state && Array.isArray(state.images)) {
    return {
      images: state.images.map((img) => ({
        ...img,
        link: typeof img.link === "string" ? img.link : "",
      })),
      mode: state.mode === "fixed" ? "fixed" : "random",
      activeId: state.activeId ?? null,
      updatedAt: state.updatedAt ?? null,
      title: typeof state.title === "string" ? state.title : "",
      subtitle: typeof state.subtitle === "string" ? state.subtitle : "",
      link: typeof state.link === "string" ? state.link : "",
      rev: Number.isFinite(state.rev) ? state.rev : 1,
      screensaverEnabled: state.screensaverEnabled !== false,
      renderMode: state.renderMode === "overlay" ? "overlay" : "inject",
      hiddenApps: Array.isArray(state.hiddenApps)
        ? state.hiddenApps.filter((value) => typeof value === "string")
        : [],
      appsRev: Number.isFinite(state.appsRev) ? state.appsRev : 0,
      screenActive: state.screenActive === true,
    };
  }
  return {
    images: [],
    mode: "random",
    activeId: null,
    updatedAt: null,
    title: "",
    subtitle: "",
    link: "",
    rev: 1,
    screensaverEnabled: true,
    renderMode: "inject",
    hiddenApps: [],
    appsRev: 0,
    screenActive: false,
  };
}

async function loadState(env) {
  const state = await env.SCREEN_KV.get(STATE_KEY, "json");
  return normalizeState(state);
}

async function saveState(env, state) {
  state.rev = (Number(state.rev) || 0) + 1;
  state.updatedAt = new Date().toISOString();
  const value = JSON.stringify(state);
  // KV 对同一个 key 的写入限制为约 1 次/秒，快速连续上传时做一次退避重试。
  for (let attempt = 0; attempt < 3; attempt += 1) {
    try {
      await env.SCREEN_KV.put(STATE_KEY, value);
      break;
    } catch (err) {
      if (attempt === 2) throw err;
      await new Promise((resolve) => setTimeout(resolve, 1100));
    }
  }
  await pushConfig(env, state);
}

/* ---------------------------------- 鉴权 ---------------------------------- */

async function checkShellPassword(request, env) {
  if (!env.SHELL_PASSWORD) {
    return {
      ok: false,
      status: 503,
      error: "服务端未配置 SHELL_PASSWORD，请运行 wrangler secret put SHELL_PASSWORD",
    };
  }
  const supplied = request.headers.get("X-Shell-Password") || "";
  const [inputHash, expectedHash] = await Promise.all([
    sha256Hex(supplied),
    sha256Hex(env.SHELL_PASSWORD),
  ]);
  if (!safeEqual(inputHash, expectedHash)) {
    return { ok: false, status: 403, error: "二级密码错误" };
  }
  return { ok: true };
}

async function isLoggedIn(request, env) {
  if (!env.ADMIN_PASSWORD) return false;

  const cookie = getCookie(request, COOKIE_NAME);
  if (!cookie) return false;

  const separator = cookie.indexOf(".");
  if (separator < 1) return false;

  const expiresRaw = cookie.slice(0, separator);
  const signature = cookie.slice(separator + 1);
  const expires = Number(expiresRaw);
  if (!Number.isFinite(expires) || expires < Date.now()) return false;

  const expected = await hmacHex(env.ADMIN_PASSWORD, `session:${expiresRaw}`);
  return safeEqual(signature, expected);
}

function getCookie(request, name) {
  const header = request.headers.get("Cookie") || "";
  for (const part of header.split(";")) {
    const trimmed = part.trim();
    const index = trimmed.indexOf("=");
    if (index === -1) continue;
    if (trimmed.slice(0, index) === name) {
      return trimmed.slice(index + 1);
    }
  }
  return null;
}

async function sha256Hex(value) {
  const digest = await crypto.subtle.digest(
    "SHA-256",
    new TextEncoder().encode(value),
  );
  return toHex(new Uint8Array(digest));
}

async function hmacHex(key, message) {
  const encoder = new TextEncoder();
  const cryptoKey = await crypto.subtle.importKey(
    "raw",
    encoder.encode(key),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"],
  );
  const signature = await crypto.subtle.sign(
    "HMAC",
    cryptoKey,
    encoder.encode(message),
  );
  return toHex(new Uint8Array(signature));
}

function toHex(bytes) {
  return Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
}

function safeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) {
    return false;
  }
  let diff = 0;
  for (let i = 0; i < a.length; i += 1) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

/* ---------------------------------- 工具 ---------------------------------- */

function sniffImageType(bytes) {
  if (bytes.length >= 3 && bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff) {
    return "image/jpeg";
  }
  if (
    bytes.length >= 8 &&
    bytes[0] === 0x89 &&
    bytes[1] === 0x50 &&
    bytes[2] === 0x4e &&
    bytes[3] === 0x47 &&
    bytes[4] === 0x0d &&
    bytes[5] === 0x0a &&
    bytes[6] === 0x1a &&
    bytes[7] === 0x0a
  ) {
    return "image/png";
  }
  if (
    bytes.length >= 12 &&
    ascii(bytes, 0, 4) === "RIFF" &&
    ascii(bytes, 8, 4) === "WEBP"
  ) {
    return "image/webp";
  }
  return null;
}

function ascii(bytes, offset, length) {
  let out = "";
  for (let i = 0; i < length; i += 1) {
    out += String.fromCharCode(bytes[offset + i]);
  }
  return out;
}

function sanitizeName(name) {
  const value = String(name || "image").replace(/[\u0000-\u001f<>"]/g, "").trim();
  return (value || "image").slice(0, 120);
}

function cleanText(value, maxLength) {
  const text = String(value || "")
    .replace(/[\u0000-\u001f\u007f<>]/g, "")
    .trim();
  return text.slice(0, maxLength);
}

/**
 * Accepts a web URL, an app deep link (scheme://...), an Android intent:// URI,
 * "package/Activity?key=value" or a bare package name. Everything else is
 * dropped. Dangerous local schemes are rejected.
 */
function cleanLink(value) {
  const text = String(value || "")
    .replace(/[\u0000-\u001f\u007f<>"']/g, "")
    .trim()
    .slice(0, 500);
  if (!text) return "";
  if (/^https?:\/\//i.test(text)) return text;
  if (/^intent:/i.test(text)) {
    return /#Intent;/i.test(text) || /;end/i.test(text) ? text : "";
  }
  const schemeMatch = text.match(/^([a-zA-Z][a-zA-Z0-9+.-]*):\/\//);
  if (schemeMatch) {
    const scheme = schemeMatch[1].toLowerCase();
    if (["file", "content", "javascript", "data", "android.resource"].includes(scheme)) {
      return "";
    }
    return text;
  }
  if (/^[A-Za-z0-9_.]+\/[A-Za-z0-9_.$]+(\?.*)?$/.test(text)) return text;
  if (/^[A-Za-z0-9_.]+$/.test(text)) return text;
  return "";
}

async function readJson(request) {
  try {
    return await request.json();
  } catch {
    return null;
  }
}

function json(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
    },
  });
}

function methodNotAllowed(allow) {
  return new Response(JSON.stringify({ error: "方法不允许" }), {
    status: 405,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      Allow: allow,
    },
  });
}

function adminPage() {
  return new Response(adminHtml, {
    headers: {
      "Content-Type": "text/html; charset=utf-8",
      "Cache-Control": "no-store",
      "X-Content-Type-Options": "nosniff",
      "X-Frame-Options": "DENY",
      "Referrer-Policy": "no-referrer",
      "Content-Security-Policy":
        "default-src 'self'; img-src 'self' blob: data:; style-src 'self' 'unsafe-inline'; script-src 'self' 'unsafe-inline'; connect-src 'self'; base-uri 'none'; frame-ancestors 'none'",
    },
  });
}
