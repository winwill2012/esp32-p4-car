const CONTROL_PATH = '/p4-intercom/rtc/';
const PROFILE_KEY = 'p4-car-server-v1';
const LEGACY_KEY = /^[0-9a-f]{64}$/i;
const PUBLIC_HOST = /^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]$/;

function serverOrigin(input) {
  const host = input.trim().toLowerCase().replace(/^https:\/\//, '').replace(/\/$/, '');
  return host.length <= 253 && PUBLIC_HOST.test(host) ? 'https://' + host : '';
}

function parseProfile(input, previous) {
  const link = /^(?:https:\/\/)?([^/?#]+)(?:\/p4-intercom(?:\/rtc)?)?\/?(?:#([^#]*))?$/i.exec(input.trim());
  const origin = link ? serverOrigin(link[1]) : '';
  if (!origin) return { error: '请输入公网 HTTPS 域名或粘贴完整遥控链接。' };

  const fragmentKey = link[2] ? link[2].split('&', 1)[0] : '';
  const inheritedKey = previous && previous.origin === origin ? previous.key : '';
  const key = LEGACY_KEY.test(fragmentKey) ? fragmentKey : inheritedKey;
  return typeof key === 'string' && LEGACY_KEY.test(key) ? { origin, key: key.toLowerCase() } : { origin };
}

function loadProfile() {
  const profile = wx.getStorageSync(PROFILE_KEY);
  if (!profile || typeof profile.origin !== 'string' || serverOrigin(profile.origin) !== profile.origin) return null;
  return { ...parseProfile(profile.origin, profile), directOnly: profile.directOnly === true };
}

function createControlUrl(profile) {
  const legacy = typeof profile.key === 'string' && LEGACY_KEY.test(profile.key) ? profile.key + '&' : '';
  return profile.origin + CONTROL_PATH + '#' + legacy + 'theme=light' + (profile.directOnly === true ? '&ice=direct' : '');
}

module.exports = { PROFILE_KEY, loadProfile, parseProfile, createControlUrl };
