const CONTROL_PATH = '/p4-intercom/rtc/';
const PROFILE_KEY = 'p4-car-server-v1';
const PUBLIC_HOST = /^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]$/;

function serverOrigin(input) {
  const host = input.trim().toLowerCase().replace(/^https:\/\//, '').replace(/\/$/, '');
  return host.length <= 253 && PUBLIC_HOST.test(host) ? 'https://' + host : '';
}

function parseProfile(input) {
  // Only use the domain from shared links. Preferences belong to this device.
  const link = /^(?:https:\/\/)?([^/?#]+)(?:\/p4-intercom(?:\/rtc)?)?\/?(?:#[^#]*)?$/i.exec(input.trim());
  const origin = link ? serverOrigin(link[1]) : '';
  return origin ? { origin } : { error: '请填写已验证的 HTTPS 业务域名，或粘贴完整遥控链接。' };
}

function loadProfile() {
  const saved = wx.getStorageSync(PROFILE_KEY) || {};
  return {
    origin: typeof saved.origin === 'string' ? serverOrigin(saved.origin) : '',
    directOnly: saved.directOnly === true,
    tiltMode: saved.tiltMode === true,
    recordMode: saved.recordMode === true,
    recordMic: saved.recordMic === true,
    recordInternal: saved.recordInternal === true,
  };
}

function createControlUrl(profile) {
  if (!profile.origin || serverOrigin(profile.origin) !== profile.origin) return '';
  const options = ['theme=light', 'mini=1'];
  if (profile.directOnly) options.push('ice=direct');
  if (profile.tiltMode) options.push('steering=tilt');
  if (profile.recordMode) {
    options.push('record=1');
    if (profile.recordMic) options.push('recordMic=1');
    if (profile.recordInternal) options.push('recordAudio=1');
  }
  return profile.origin + CONTROL_PATH + '#' + options.join('&');
}

module.exports = { PROFILE_KEY, loadProfile, parseProfile, createControlUrl };
