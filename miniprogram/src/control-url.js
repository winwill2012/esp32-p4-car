const CONTROL_PATH = '/p4-intercom/rtc/';
const PROFILE_KEY = 'p4-car-server-v1';
const PUBLIC_HOST = /^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]$/;

function isServerIp(host) {
  const parts = host.split('.');
  return parts.length === 4 && parts.every(part => /^(?:0|[1-9]\d{0,2})$/.test(part) && Number(part) <= 255)
    && Number(parts[0]) > 0 && Number(parts[0]) < 224 && parts[0] !== '127'
    && !(parts[0] === '169' && parts[1] === '254');
}

// A preview may still be blocked by WeChat. Never send a raw IP to a release WebView.
function canPreviewIp() {
  try {
    const version = wx.getAccountInfoSync().miniProgram.envVersion;
    return version === 'develop' || version === 'trial';
  } catch {
    return false;
  }
}

function serverOrigin(input) {
  if (typeof input !== 'string') return '';
  const host = input.trim().toLowerCase().replace(/^https:\/\//, '').replace(/\/$/, '').replace(/:443$/, '');
  return host.length <= 253 && (PUBLIC_HOST.test(host) || isServerIp(host)) ? 'https://' + host : '';
}

function parseProfile(input) {
  // Only take the host from shared links. Preferences belong to this device.
  if (typeof input !== 'string') return { error: '请填写服务器地址。' };
  const link = /^(?:https:\/\/)?([^/?#]+)(?:\/p4-intercom(?:\/rtc)?)?\/?(?:#[^#]*)?$/i.exec(input.trim());
  const origin = link ? serverOrigin(link[1]) : '';
  return origin ? { origin } : { error: '请输入正确的 IPv4 地址、域名或 HTTPS 遥控链接。' };
}

function isIpAddress(input) {
  const { origin } = parseProfile(input);
  return Boolean(origin && isServerIp(origin.slice('https://'.length)));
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

function buildLink(profile, mini) {
  if (!profile.origin || serverOrigin(profile.origin) !== profile.origin) return '';
  const options = ['theme=light'];
  if (mini) options.push('mini=1');
  if (profile.directOnly) options.push('ice=direct');
  if (profile.tiltMode) options.push('steering=tilt');
  if (profile.recordMode) {
    options.push('record=1');
    if (profile.recordMic) options.push('recordMic=1');
    if (profile.recordInternal) options.push('recordAudio=1');
  }
  return profile.origin + CONTROL_PATH + '#' + options.join('&');
}

function createControlUrl(profile) {
  if (isIpAddress(profile.origin) && !canPreviewIp()) return '';
  return buildLink(profile, true);
}

function copyBrowserLink(profile) {
  const data = buildLink(profile, false);
  if (!data) return;
  wx.setClipboardData({
    data,
    success: () => wx.showToast({ title: '已复制，请到手机浏览器粘贴打开', icon: 'none' }),
    fail: () => wx.showToast({ title: '复制失败，请检查剪贴板权限', icon: 'none' }),
  });
}

module.exports = {
  PROFILE_KEY, loadProfile, parseProfile, createControlUrl, isIpAddress, canPreviewIp, copyBrowserLink,
};
