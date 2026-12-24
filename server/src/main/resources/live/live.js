"use strict";

// The live view: signs in like any other device and shows the server at work. Everything people
// wrote goes into the page as text (`textContent`), never as HTML.

const $ = (id) => document.getElementById(id);

/** A new element with a class and a text. */
function make(tag, className, text) {
  const element = document.createElement(tag);
  if (className) element.className = className;
  if (text !== undefined) element.textContent = text;
  return element;
}

// ---- the session ----

const STORE = "kpui.live.session";

const readSession = () => {
  try {
    return JSON.parse(localStorage.getItem(STORE));
  } catch {
    return null;
  }
};
const writeSession = (session) =>
  session ? localStorage.setItem(STORE, JSON.stringify(session)) : localStorage.removeItem(STORE);

/** An answer that is no success: `code` is the contract's problem code. */
class Refused extends Error {
  constructor(status, problem) {
    super(problem?.detail || problem?.title || `The server answered ${status}.`);
    this.status = status;
    this.code = problem?.code;
    this.fields = problem?.errors;
  }
}

async function send(path, options = {}) {
  const response = await fetch(path, { cache: "no-store", ...options });
  if (!response.ok) throw new Refused(response.status, await response.json().catch(() => null));
  return response;
}

const post = (path, body, headers = {}) =>
  send(path, { method: "POST", headers: { "Content-Type": "application/json", ...headers }, body: JSON.stringify(body) });

/**
 * An access token that is good for a while yet. A refresh token works once, and using it twice
 * signs the device out, so tabs of this page take turns and look first whether another did it.
 */
async function accessToken(refused) {
  const stale = (session) => session.access_token === refused || Date.parse(session.access_expires_at) - Date.now() < 30_000;
  const known = readSession();
  if (!known) throw new Refused(401);
  if (!stale(known)) return known.access_token;
  const refresh = async () => {
    const session = readSession();
    if (!session) throw new Refused(401);
    if (!stale(session)) return session.access_token;
    const renewed = await (await post("/api/v1/auth/refresh", { refresh_token: session.refresh_token })).json();
    writeSession(renewed);
    return renewed.access_token;
  };
  return navigator.locks ? navigator.locks.request(STORE, refresh) : refresh();
}

/** Asks the API as the signed-in device, once more with a new token if this one is refused. */
async function api(path, options = {}) {
  const ask = (token) => send(path, { ...options, headers: { Authorization: `Bearer ${token}` } });
  const token = await accessToken();
  try {
    return await ask(token);
  } catch (error) {
    if (error.status !== 401) throw error;
    return ask(await accessToken(token));
  }
}

const getJson = async (path, options) => (await api(path, options)).json();

// ---- signing in ----

let creating = false;

function showSignIn(message) {
  stopWatching();
  $("live").hidden = true;
  $("sign-in").hidden = false;
  // The next one to sign in may be another person.
  entities = new Map();
  fresh.clear();
  devices = new Map();
  lastRequest = new Map();
  requests = [];
  syncToken = status = null;
  backupError = null;
  hideInvite();
  invites = [];
  withdrawing = null;
  showInvites();
  showForm(Boolean(setup));
  if (setup) $("token").value = setup;
  $("token-row").hidden = !creating || Boolean(setup);
  showError(message);
}

/** The form signs in, or with [first] makes the server's first account. */
function showForm(first) {
  creating = first;
  $("form-title").textContent = first ? "Create the first account" : "Sign in";
  $("form-text").textContent = first
    ? "It is yours, and it may manage this server. The apps on your devices sign in with the same username and password."
    : "With an admin account of this server.";
  $("submit").textContent = first ? "Create account" : "Sign in";
  $("switch").textContent = first ? "I have an account" : "First start? Create the first account";
  $("token-row").hidden = $("name-row").hidden = !first;
  for (const id of ["username-hint", "name-hint", "password-hint"]) $(id).hidden = !first;
  $("token").required = $("name").required = first;
  $("password").autocomplete = first ? "new-password" : "current-password";
  $("code-row").hidden = true;
  showError();
}

function showError(message) {
  $("form-error").textContent = message || "";
  $("form-error").hidden = !message;
}

const MIN_PASSWORD = 10;

/** What to change about the new account, in plain words, or null when the server will take it. */
function problemOf(username, name, password) {
  const strange = username.match(/[^a-z0-9._-]/u)?.[0];
  if (strange) {
    const what = /\s/u.test(strange) ? "spaces" : `the character ${strange}`;
    return ["username", `A username cannot have ${what}. Use letters from a to z, digits, dots, _ or - instead.`];
  }
  if (username.length < 2) return ["username", "This username is too short. Use at least 2 characters."];
  if (username.length > 32) return ["username", "This username is too long. Use at most 32 characters."];
  if (!/^[a-z0-9]/.test(username)) return ["username", "Start the username with a letter or a digit."];
  if (!name) return ["name", "Enter your name, as people read it."];
  if (password.length < MIN_PASSWORD) {
    const missing = MIN_PASSWORD - password.length;
    return ["password", `This password is too short. Add at least ${missing} more ${missing === 1 ? "character" : "characters"}.`];
  }
  return null;
}

/** The username as the server keeps it: without the spaces around it, in small letters. */
function smallUsername() {
  $("username").value = $("username").value.trim().toLowerCase();
  return $("username").value;
}

/** What the form calls the fields of a request. */
const FIELDS = { username: "Username", display_name: "Your name", password: "Password", invite_token: "Setup token", totp_code: "Code" };

const MESSAGES = {
  "auth.invalid_credentials": "The username or the password is wrong.",
  "auth.totp_required": "This account needs the code from your authenticator app too.",
  "auth.totp_invalid": "The code is wrong or was used already.",
  "auth.invite_invalid": "This page was opened with an old setup token, or the first account exists already. If you have an account, sign in. If not, stop the server and start it again.",
  "auth.username_taken": "Another account has this username. Choose a different one.",
  "auth.admin_required": "This account may not watch the server. Sign in with the first account, or with another admin's.",
};

function messageFor(error) {
  if (!(error instanceof Refused)) return "The server does not answer. Is it running?";
  const field = error.fields?.[0];
  return MESSAGES[error.code] || (field ? `${FIELDS[field.field] ?? field.field} ${field.message}.` : error.message);
}

async function submitForm(event) {
  event.preventDefault();
  showError();
  const device = { name: "Live view", platform: "web" };
  const username = smallUsername();
  const password = $("password").value;
  const problem = creating && problemOf(username, $("name").value.trim(), password);
  if (problem) {
    showError(problem[1]);
    $(problem[0]).focus();
    return;
  }
  $("submit").disabled = true;
  try {
    const answer = creating
      ? await post("/api/v1/auth/register", { invite_token: $("token").value.trim(), username, display_name: $("name").value.trim(), password, device })
      : await post("/api/v1/auth/login", { username, password, device, ...($("code").value ? { totp_code: $("code").value.trim() } : {}) });
    const session = await answer.json();
    if (session.account.role !== "admin") {
      await send("/api/v1/auth/logout", { method: "POST", headers: { Authorization: `Bearer ${session.access_token}` } }).catch(() => {});
      throw new Refused(403, { code: "auth.admin_required" });
    }
    writeSession(session);
    // The first account exists now: signing out leads to signing in, not to making it again.
    setup = null;
    $("password").value = $("code").value = $("token").value = "";
    watch();
  } catch (error) {
    if (error.code === "auth.totp_required") {
      $("code-row").hidden = false;
      $("code").focus();
    }
    showError(messageFor(error));
  } finally {
    $("submit").disabled = false;
  }
}

async function signOut() {
  await api("/api/v1/auth/logout", { method: "POST" }).catch(() => {});
  writeSession(null);
  showSignIn();
}

// ---- what is stored ----

const NAMES = {
  notes: "Notes",
  note_folders: "Note folders",
  tasks: "Tasks",
  task_lists: "Task lists",
  files: "Files",
  folders: "Folders",
  photos: "Photos",
  albums: "Albums",
  address_books: "Address books",
  contacts: "Contacts",
  calendars: "Calendars",
  calendar_items: "Calendar entries",
};
const SHOWN = 100;

let entities = new Map();
let syncToken = null;
let collection = "notes";
/** When the entities that changed while the page was open arrived, for as long as they are marked. */
const fresh = new Map();
const FRESH_MILLIS = 5_000;

const keyOf = (entity) => `${entity.space_id}/${entity.collection}/${entity.id}`;

/** Pulls what changed since the last pull; everything the first time. */
async function pull(signal) {
  let token = syncToken;
  // A full state replaces what is shown only once it is whole; a pull that breaks off starts anew.
  let snapshot = token === null ? new Map() : null;
  let more = true;
  while (more) {
    const since = token ? `&token=${encodeURIComponent(token)}` : "";
    const batch = await getJson(`/api/v1/sync/changes?limit=1000${since}`, { signal });
    if (batch.reset) snapshot = new Map();
    for (const entity of batch.changes) {
      const key = keyOf(entity);
      const target = snapshot || entities;
      if (entity.deleted) target.delete(key);
      else target.set(key, entity);
      if (!snapshot) fresh.set(key, performance.now());
    }
    token = batch.token;
    more = batch.has_more;
    if (!snapshot) syncToken = token;
  }
  if (snapshot) {
    entities = snapshot;
    syncToken = token;
  }
  showItems();
}

/** The line and the text by which a person knows an entity, whatever its collection. */
function describe(entity) {
  const payload = entity.payload;
  if (entity.payload_format === "e2ee-v1") return { name: "Encrypted", text: "Only your devices can read this." };
  const line = (payload.vcard || payload.icalendar || "").match(/^(?:FN|SUMMARY)[^:\r\n]*:(.*)$/m)?.[1].replace(/\\(.)/g, "$1");
  const name = payload.title || payload.name || line;
  const done = entity.collection === "tasks" && payload.done;
  return { name: `${done ? "✓ " : ""}${name || "Untitled"}`, text: payload.body || payload.notes || "" };
}

function showItems() {
  const counts = new Map([["notes", 0]]);
  for (const entity of entities.values()) counts.set(entity.collection, (counts.get(entity.collection) || 0) + 1);
  if (!counts.has(collection)) collection = "notes";
  $("collections").replaceChildren(
    ...[...counts].map(([name, count]) => {
      const chip = make("button", "", `${NAMES[name] || name} ${count}`);
      chip.type = "button";
      chip.setAttribute("aria-pressed", String(name === collection));
      chip.addEventListener("click", () => {
        collection = name;
        showItems();
      });
      return chip;
    }),
  );

  const now = performance.now();
  for (const [key, since] of fresh) if (now - since > FRESH_MILLIS) fresh.delete(key);
  const items = [...entities.values()].filter((entity) => entity.collection === collection).sort((a, b) => Date.parse(b.updated_at) - Date.parse(a.updated_at));
  $("items").replaceChildren(
    ...items.slice(0, SHOWN).map((entity) => {
      const { name, text } = describe(entity);
      const since = fresh.get(keyOf(entity));
      const item = make("li", since === undefined ? "" : "fresh");
      // The list is made anew while the mark fades: it goes on where it was.
      if (since !== undefined) item.style.animationDelay = `${Math.round(since - now)}ms`;
      item.append(make("p", "name", name));
      if (text) item.append(make("p", "text", text));
      const by = entity.updated_by_device ? `from ${deviceName(entity.updated_by_device)}` : "";
      const trash = entity.payload?.trashed_at ? "in the trash" : "";
      item.append(make("p", "meta", [moment(entity.updated_at), by, trash].filter(Boolean).join(" · ")));
      return item;
    }),
  );
  $("items-more").hidden = items.length <= SHOWN;
  $("items-more").textContent = `And ${items.length - SHOWN} older ones.`;
  $("empty").hidden = entities.size > 0;
}

// ---- devices and the server ----

let devices = new Map();
let status = null;
/** When each device last asked for something, from the requests seen. */
let lastRequest = new Map();

const deviceName = (id) => devices.get(id)?.name || "a device signed out since";

async function loadDevices(signal) {
  const found = new Map();
  let cursor = null;
  do {
    const page = await getJson(`/api/v1/devices?limit=100${cursor ? `&cursor=${encodeURIComponent(cursor)}` : ""}`, { signal });
    for (const device of page.items) found.set(device.id, device);
    cursor = page.next_cursor;
  } while (cursor);
  devices = found;
}

function showDevices() {
  const connected = new Set(status?.connected_devices);
  const rank = (device) => (device.current ? 2 : connected.has(device.id) ? 0 : 1);
  $("devices").replaceChildren(
    ...[...devices.values()].sort((a, b) => rank(a) - rank(b) || a.name.localeCompare(b.name)).map((device) => {
      const online = connected.has(device.id);
      const item = make("li", online ? "on" : "off");
      const seen = lastRequest.get(device.id);
      const when = device.current ? "this page" : online ? "connected" : seen ? `last request ${moment(seen)}` : `last seen ${day(device.last_seen_on)}`;
      item.append(make("span", "dot"), make("span", "name", device.name), make("span", "meta", `${device.platform} · ${when}`));
      return item;
    }),
  );
}

async function loadStatus(signal) {
  status = await getJson("/api/v1/server/status", { signal });
  const own = readSession()?.device.id;
  const apps = status.connected_devices.filter((id) => id !== own).length + status.connected_others;
  $("connected").textContent = String(apps);
  $("database").textContent = `${status.database === "sqlite" ? "SQLite" : status.database === "postgresql" ? "PostgreSQL" : status.database}, ${size(status.database_bytes)}`;
  $("memory").textContent = size(status.memory_bytes);
  showUptime();
  showBackup();
  showDevices();
  showHome();
  showPeople();
}

/** Where a phone in the same network finds the server, and the code that its app will ask about. */
function showHome() {
  const home = status.home_network;
  $("home").hidden = !home;
  $("home-off").hidden = Boolean(home);
  if (!home) return;
  $("home-addresses").textContent = home.addresses.join(" or ") || "This computer is in no network now.";
  $("home-code").textContent = home.code;
}

/** When the server last backed itself up; that a try failed matters more than when the one before was. */
function showBackup() {
  const backups = status.backups;
  $("backup-tile").hidden = !backups;
  if (!backups) return;
  $("backup").textContent = backups.failed ? "Failed, see the log" : backups.last_at ? moment(backups.last_at) : "None yet";
  $("backup").classList.toggle("error", backups.failed);
  $("backup-note").textContent = backupError || `${backups.kept} kept`;
  $("backup-note").classList.toggle("error", Boolean(backupError));
  $("back-up").disabled = backingUp;
  $("back-up").textContent = backingUp ? "Backing up…" : "Back up now";
}

let backingUp = false;
let backupError = null;

/** Backs the server up now; with many photos that takes a while. */
async function backUp() {
  backingUp = true;
  backupError = null;
  showBackup();
  try {
    status.backups = await (await api("/api/v1/server/backups", { method: "POST" })).json();
  } catch (error) {
    backupError = messageFor(error);
    if (error.code === "server.backup_failed") status.backups.failed = true;
  } finally {
    backingUp = false;
    if (status) showBackup();
  }
}

function showPeople() {
  const others = status.accounts - 1;
  $("people").textContent = others <= 0 ? "Only you have an account here." : others === 1 ? "One other account." : `${others} other accounts.`;
}

/** The invites nobody used yet, and the one that a click asked about before withdrawing it. */
let invites = [];
let withdrawing = null;

async function loadInvites(signal) {
  const open = (await getJson("/api/v1/invites", { signal })).items;
  // Asked every few seconds: the same ones stay as they are, with the focus that a button has.
  if (JSON.stringify(open) === JSON.stringify(invites)) return;
  invites = open;
  showInvites();
}

function showInvites() {
  $("open-invites").hidden = !invites.length;
  $("invites").replaceChildren(
    ...invites.map((invite) => {
      const item = make("li");
      const by = invite.created_by === readSession()?.account.username ? "you" : invite.created_by || "the command line";
      item.append(make("span", "name", `Made ${moment(invite.created_at)} by ${by}`));
      const asked = withdrawing === invite.id;
      const button = make("button", asked ? "danger" : "", asked ? "Yes, withdraw" : "Withdraw");
      button.addEventListener("click", () => (asked ? withdraw(invite) : askToWithdraw(invite)));
      item.append(button);
      const until = `Good until ${new Date(invite.expires_at).toLocaleDateString()}`;
      item.append(make("span", "meta", asked ? "Whoever has it can no longer make an account with it." : invite.role === "admin" ? `${until}, makes an admin` : until));
      return item;
    }),
  );
}

function askToWithdraw(invite) {
  withdrawing = invite.id;
  showInvites();
  $("invites").querySelector(".danger")?.focus();
}

async function withdraw(invite) {
  withdrawing = null;
  $("invite-error").hidden = true;
  try {
    await api(`/api/v1/invites/${invite.id}`, { method: "DELETE" });
    // The text to send, if it is this invite's, is worth nothing now.
    if ($("invited").dataset.id === invite.id) hideInvite();
  } catch (error) {
    $("invite-error").textContent = error.status === 404 ? "This invite was used already, or ran out." : messageFor(error);
    $("invite-error").hidden = false;
  }
  showInvites();
  await loadInvites().catch(() => {});
}

async function invite() {
  $("invite").disabled = true;
  $("invite-error").hidden = true;
  try {
    const made = await (await api("/api/v1/invites", { method: "POST" })).json();
    // The words are those of the apps, which read the server and the token out of the whole text.
    const home = status?.home_network?.addresses[0];
    const lines = [`An invite to my kpui server, until ${made.expires_at.slice(0, 10)}.`, home && `Server: ${home}`, `Invite: ${made.token}`];
    $("invite-token").textContent = lines.filter(Boolean).join("\n");
    $("invited").hidden = false;
    $("invited").dataset.id = made.id;
    $("invite").textContent = "Invite one more";
    loadInvites().catch(() => {});
  } catch (error) {
    $("invite-error").textContent = messageFor(error);
    $("invite-error").hidden = false;
  } finally {
    $("invite").disabled = false;
  }
}

function hideInvite() {
  $("invite-token").textContent = "";
  $("invited").hidden = $("invite-error").hidden = true;
  $("invite").textContent = "Invite someone";
}

function showUptime() {
  if (!status) return;
  const minutes = Math.max(0, Math.floor((Date.now() - Date.parse(status.started_at)) / 60_000));
  const hours = Math.floor(minutes / 60);
  $("uptime").textContent = hours >= 48 ? `${Math.floor(hours / 24)} days` : hours ? `${hours} h ${minutes % 60} min` : `${minutes} min`;
}

// ---- requests ----

const KEPT = 200;
let requests = [];

/** What the common requests are for, in words. */
const MEANING = {
  "POST /api/v1/sync/push": "Sent changes",
  "GET /api/v1/sync/changes": "Fetched changes",
  "GET /api/v1/events": "Was connected",
  "POST /api/v1/auth/login": "Signed in",
  "POST /api/v1/auth/register": "Created an account",
  "POST /api/v1/auth/refresh": "Renewed its sign-in",
  "POST /api/v1/auth/logout": "Signed out",
  "POST /api/v1/invites": "Made an invite",
  "GET /api/v1/invites": "Listed the open invites",
  "DELETE /api/v1/invites/{invite_id}": "Withdrew an invite",
  "POST /api/v1/account/export": "Downloaded everything of the account",
  "DELETE /api/v1/account": "Erased the account",
  "POST /api/v1/account/password": "Changed the password",
  "GET /api/v1/account": "Read the account",
  "GET /api/v1/account/storage": "Read the storage in use",
  "GET /api/v1/devices": "Listed the devices",
  "GET /api/v1/spaces": "Listed the spaces",
  "POST /api/v1/spaces/{space_id}/uploads": "Started an upload",
  "GET /api/v1/server/requests": "Watched the requests",
  "GET /api/v1/server/status": "Read the server's state",
  "POST /api/v1/server/backups": "Backed the server up",
  "GET /healthz": "Checked that the server runs",
  "GET /readyz": "Checked that the server is ready",
};

function requestRow(request) {
  const row = make("li");
  const route = `${request.method} ${request.route}`;
  const meaning = MEANING[route];
  row.append(make("span", "what", meaning || route));
  const kind = request.status >= 500 ? "bad" : request.status >= 400 ? "warn" : "good";
  row.append(make("span", `status ${kind}`, String(request.status)));
  const who = request.from === "own" ? deviceName(request.device_id) : request.from === "other" ? "another account" : request.status === 401 ? "not signed in" : "";
  row.append(make("span", "meta", [time(request.at), who, duration(request.duration_ms), meaning ? route : ""].filter(Boolean).join(" · ")));
  return row;
}

const isOfThisPage = (request) => request.route.startsWith("/live") || (request.device_id && request.device_id === readSession()?.device.id);
const isShown = (request) => $("show-own").checked || !isOfThisPage(request);

function showRequests() {
  const shown = requests.filter(isShown);
  $("requests").replaceChildren(...shown.map(requestRow));
  $("requests-empty").hidden = shown.length > 0;
}

/** Shows [batch], the newest last, above what is there. */
function addRequests(batch, live) {
  for (const request of batch) {
    requests.unshift(request);
    if (request.from === "own") lastRequest.set(request.device_id, request.at);
    if (!isShown(request)) continue;
    const row = requestRow(request);
    if (live) row.className = "fresh";
    $("requests").prepend(row);
    $("requests-empty").hidden = true;
  }
  requests.length = Math.min(requests.length, KEPT);
  while ($("requests").children.length > KEPT) $("requests").lastChild.remove();
}

// ---- watching ----

/** Everything that runs while the page is shown ends with this. */
let watching = null;

function stopWatching() {
  watching?.abort();
  watching = null;
}

const pause = (millis, signal) =>
  new Promise((resolve) => {
    const timer = setTimeout(resolve, millis);
    signal.addEventListener("abort", () => (clearTimeout(timer), resolve()), { once: true });
  });

/** Reads an event stream; `EventSource` cannot send the access token. Returns when it ends. */
async function readStream(path, signal, onOpen, onEvents) {
  const response = await api(path, { signal });
  onOpen();
  const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
  let rest = "";
  while (true) {
    const { value, done } = await reader.read();
    if (done) return;
    const blocks = (rest + value).replaceAll("\r\n", "\n").split("\n\n");
    rest = blocks.pop();
    const events = [];
    for (const block of blocks) {
      let name = "message";
      let data = "";
      for (const line of block.split("\n")) {
        if (line.startsWith("event:")) name = line.slice(6).trim();
        else if (line.startsWith("data:")) data += line.slice(5).trim();
      }
      if (data) events.push({ name, data: JSON.parse(data) });
    }
    if (events.length) onEvents(events);
  }
}

/** Keeps a stream open until [signal]: an ended one is opened again, ever less eagerly. */
async function keepStream(path, signal, onOpen, onEvents) {
  let wait = 1_000;
  while (!signal.aborted) {
    try {
      await readStream(path, signal, () => ((wait = 1_000), onOpen()), onEvents);
    } catch (error) {
      if (signal.aborted) return;
      if (isOver(error)) return leave(error);
    }
    if (signal.aborted) return;
    setConnected(false);
    await pause(wait, signal);
    wait = Math.min(wait * 2, 30_000);
  }
}

/** Whether [error] says that this sign-in is no longer good here. */
const isOver = (error) => error instanceof Refused && [401, 403, 404].includes(error.status);

function leave(error) {
  if (!watching) return;
  if (error.status === 401) writeSession(null);
  showSignIn(error.status === 401 ? "You were signed out." : messageFor(error));
}

function setConnected(connected) {
  $("state").className = connected ? "state on" : "state";
  $("state-text").textContent = connected ? "Live" : "No connection, trying again";
}

/**
 * Runs [work] once at a time; calls during a run lead to one more run after it, and a failed one
 * is tried again after a moment.
 */
function once(work, signal) {
  let running = false;
  let again = false;
  let failed = false;
  const run = async () => {
    again = true;
    if (running) return;
    running = true;
    try {
      while (again && !signal.aborted) {
        again = false;
        await work(signal);
      }
    } catch (error) {
      if (signal.aborted) return;
      if (isOver(error)) return leave(error);
      failed = true;
    } finally {
      running = false;
    }
    if (failed) {
      failed = false;
      await pause(5_000, signal);
      if (!signal.aborted) run();
    }
  };
  return run;
}

function watch() {
  if (watching) return;
  watching = new AbortController();
  const { signal } = watching;
  $("sign-in").hidden = true;
  $("live").hidden = false;
  $("account").textContent = readSession().account.display_name;

  const refreshItems = once(pull, signal);
  const refreshState = once(async (signal) => {
    await loadDevices(signal);
    await loadStatus(signal);
    await loadInvites(signal);
    showItems();
    showRequests();
  }, signal);
  const refreshStatus = once(async (signal) => {
    await loadStatus(signal);
    await loadInvites(signal);
  }, signal);

  keepStream("/api/v1/events", signal, refreshItems, (events) => {
    // Another set of spaces: what is stored may have grown or shrunk without a change.
    if (events.some((event) => event.name === "spaces")) syncToken = null;
    refreshItems();
  });

  // The stream starts with the requests the server remembers, which replace the ones shown.
  let live = false;
  keepStream(
    "/api/v1/server/requests",
    signal,
    () => {
      live = false;
      requests = [];
      showRequests();
      setConnected(true);
      refreshState();
      setTimeout(() => (live = true), 1_000);
    },
    (events) => {
      const batch = events.map((event) => event.data);
      addRequests(batch, live);
      const others = batch.filter((request) => request.from === "own" && request.device_id !== readSession()?.device.id);
      if (others.some((request) => !devices.has(request.device_id))) refreshState();
      else if (others.length) showDevices();
    },
  );

  const tick = setInterval(refreshStatus, 10_000);
  signal.addEventListener("abort", () => clearInterval(tick));
}

// ---- words and numbers ----

const time = (at) => new Date(at).toLocaleTimeString();
const day = (date) => new Date(`${date}T00:00`).toLocaleDateString();
const moment = (at) => (new Date(at).toDateString() === new Date().toDateString() ? time(at) : new Date(at).toLocaleString());

function size(bytes) {
  const mebibytes = bytes / 1_048_576;
  return mebibytes >= 1024 ? `${(mebibytes / 1024).toFixed(1)} GB` : mebibytes >= 0.95 ? `${mebibytes.toFixed(mebibytes < 10 ? 1 : 0)} MB` : `${Math.ceil(bytes / 1024)} KB`;
}

function duration(millis) {
  return millis >= 60_000 ? `${Math.round(millis / 60_000)} min` : millis >= 1_000 ? `${(millis / 1_000).toFixed(1)} s` : `${Math.round(millis)} ms`;
}

// ---- start ----

$("form").addEventListener("submit", submitForm);
$("username").addEventListener("change", smallUsername);
$("switch").addEventListener("click", () => showForm(!creating));
$("sign-out").addEventListener("click", signOut);
$("invite").addEventListener("click", invite);
$("back-up").addEventListener("click", backUp);
$("show-own").addEventListener("change", showRequests);
for (const element of document.querySelectorAll(".address")) element.textContent = location.host;

// The start script opens the page with the setup token in the fragment, which browsers send to
// no server; it leaves the address at once, so that it stays out of the history.
let setup = new URLSearchParams(location.hash.slice(1)).get("setup");
if (location.hash) history.replaceState(null, "", location.pathname);

// A page nobody looks at asks for nothing and holds no connection.
document.addEventListener("visibilitychange", () => {
  if (document.hidden) stopWatching();
  else if (readSession() && !$("live").hidden) watch();
});
addEventListener("storage", (event) => {
  if (event.key === STORE && !event.newValue && !$("live").hidden) showSignIn("You signed out in another tab.");
});

if (readSession()) {
  $("live").hidden = false;
  if (!document.hidden) watch();
} else {
  showSignIn();
}
