const assert = require('node:assert/strict');
const { test } = require('node:test');
const { PROFILE_KEY, loadProfile, parseProfile, createControlUrl } = require('../src/control-url');

const base = 'https://rc.example.com';
const control = base + '/p4-intercom/rtc/#theme=light&mini=1';
const pages = [];
global.Page = page => pages.push(page);
require('../src/pages/drive/drive');
require('../src/pages/profile/profile');
delete global.Page;
const [drive, settings] = pages;

function launch(page, saved) {
  global.wx = {
    saved,
    tabs: [],
    getWindowInfo() { return { statusBarHeight: 31 }; },
    getStorageSync(key) { assert.equal(key, PROFILE_KEY); return this.saved; },
    setStorageSync(key, profile) { assert.equal(key, PROFILE_KEY); this.saved = profile; },
    setKeepScreenOn({ keepScreenOn }) { this.awake = keepScreenOn; },
    switchTab({ url }) { this.tabs.push(url); },
    showToast({ title }) { this.toast = title; },
  };
  const instance = {
    ...page,
    data: { ...page.data },
    updates: [],
    setData(patch, ready) {
      this.updates.push(patch);
      Object.assign(this.data, patch);
      if (ready) ready();
    },
  };
  if (instance.onLoad) instance.onLoad();
  instance.onShow();
  return instance;
}

test('accepts business domains and control links without inheriting shared options', () => {
  for (const link of [' Rc.Example.Com ', base, base + '/', base + '/p4-intercom', control + '&recordMic=1']) {
    assert.deepEqual(parseProfile(link), { origin: base });
  }
  for (const invalid of ['', 'http://rc.example.com', '127.0.0.1', 'localhost',
    'rc.example.com:8080', base + '/other', base + '@example.org', base + '?x=1']) {
    assert.ok(parseProfile(invalid).error);
  }
});

test('keeps old server and direct-only preference and discards obsolete credentials', () => {
  const old = { origin: base, key: 'a'.repeat(64), directOnly: true };
  const page = launch(settings, old);
  assert.equal(page.data.host, 'rc.example.com');
  assert.equal(page.data.statusBar, 31);
  assert.equal(createControlUrl(loadProfile()), control + '&ice=direct');
  assert.equal('key' in page.data.profile, false);
  wx.saved = { origin: 'javascript:0', recordMode: 'true' };
  assert.equal(loadProfile().recordMode, false);
  assert.equal(createControlUrl(loadProfile()), '');
});

test('first launch routes to settings once and keeps an unconfigured fallback', () => {
  const page = launch(drive);
  page.onShow();
  assert.deepEqual(wx.tabs, ['/pages/profile/profile']);
  assert.equal(page.data.controlUrl, '');
  assert.equal(page.data.configured, false);
});

test('new settings persist across address edits and activate audio only in recording mode', () => {
  const page = launch(settings);
  const set = (key, value) => page.onSwitch({ currentTarget: { dataset: { key } }, detail: { value } });
  for (const key of ['directOnly', 'recordMic', 'recordInternal']) set(key, true);
  page.selectControls({ currentTarget: { dataset: { tilt: true } } });
  page.openDialog({ currentTarget: { dataset: { dialog: 'address' } } });
  wx.getClipboardData = ({ success }) => success({ data: control + '&unknown=1' });
  page.paste();
  assert.equal(page.data.server, 'rc.example.com');
  page.saveAddress();
  assert.deepEqual(wx.tabs, ['/pages/drive/drive']);
  const tilted = control + '&ice=direct&steering=tilt';
  assert.equal(createControlUrl(loadProfile()), tilted);
  set('recordMode', true);
  assert.equal(createControlUrl(loadProfile()), tilted + '&record=1&recordMic=1&recordAudio=1');
  set('recordMic', false);
  assert.equal(createControlUrl(loadProfile()), tilted + '&record=1&recordAudio=1');
  set('recordMode', false);
  assert.equal(createControlUrl(loadProfile()), tilted);
  assert.equal(loadProfile().recordInternal, true);
});

test('invalid input or storage failure does not connect or replace working settings', () => {
  const page = launch(settings, { origin: base });
  page.onServerInput({ detail: { value: 'invalid' } });
  page.saveAddress();
  assert.ok(page.data.error);
  page.onServerInput({ detail: { value: 'valid.example.com' } });
  wx.setStorageSync = () => { throw new Error('quota'); };
  page.saveAddress();
  assert.ok(wx.toast);
  assert.equal(page.data.profile.origin, base);
  assert.deepEqual(wx.tabs, []);
});

test('preserves WebView across tabs and remounts on active fragment changes', () => {
  const page = launch(drive, { origin: base });
  assert.equal(page.data.controlUrl, control);
  page.onHide();
  assert.equal(wx.awake, false);
  wx.saved.recordMic = true;
  page.onShow();
  assert.equal(wx.awake, true);
  assert.equal(page.updates.length, 1);
  wx.saved.recordMode = true;
  page.onShow();
  assert.equal(page.data.recordMode, true);
  assert.deepEqual(page.updates.map(item => item.controlUrl), [control, '', control + '&record=1&recordMic=1']);
});

test('WebView load error shows a friendly message and supports retry', () => {
  const page = launch(drive, { origin: base });
  page.onWebError({ detail: { errMsg: 'web-view load failed due to not in domain list ' + base } });
  assert.equal(page.data.controlUrl, '');
  assert.match(page.data.error, /业务域名/);
  assert.ok(!page.data.error.includes(base));
  page.retry();
  assert.equal(page.data.controlUrl, control);
  assert.equal(page.data.error, '');
});
