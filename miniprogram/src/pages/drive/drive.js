const { loadProfile, createControlUrl, isIpAddress, copyBrowserLink } = require('../../control-url');

function webErrorMessage(detail, isIp) {
  const diagnostic = [detail.errMsg, detail.message, detail.errCode, detail.errorCode]
    .filter(value => typeof value === 'string' || typeof value === 'number')
    .join(' ');

  if (/certificate|\bssl\b|\btls\b|证书/i.test(diagnostic)) {
    return '服务器 HTTPS 连接失败。请联系管理员检查站点证书。';
  }
  if (/业务域名|domain.*(?:list|valid|whitelist|allow)|not.*allowed.*domain/i.test(diagnostic)) {
    if (isIp) return '微信拦截了这个 IP 地址。请复制链接到手机浏览器打开，或改用已验证的业务域名。';
    return '微信未放行这个服务器的域名。请在小程序后台添加并验证对应的业务域名。';
  }
  if (/timeout|net::|network|超时|网络/i.test(diagnostic)) {
    return '暂时无法连接服务器。请检查网络后重试。';
  }
  return isIp ? '微信未能打开 IP 地址，请检查网络或复制链接到手机浏览器打开。'
    : '请检查网络后重试。如果仍无法打开，请联系管理员确认小程序的业务域名配置。';
}

Page({
  data: { controlUrl: '', configured: false, error: '', recordMode: false, ipAddress: false, browserOnly: false },

  onShow() {
    const profile = loadProfile();
    const controlUrl = createControlUrl(profile);
    const ipAddress = isIpAddress(profile.origin);
    // WeChat can share local preferences between a preview and the published app.
    if (ipAddress && !controlUrl) {
      this.profileUrl = '';
      this.setData({
        controlUrl: '', configured: true, ipAddress: true, browserOnly: true, recordMode: false,
        error: '之前保存的是 IP 地址。请复制链接到手机浏览器打开，或在设置中填写已验证的业务域名。',
      });
      return;
    }
    const firstVisit = this.profileUrl === undefined;
    if (controlUrl !== this.profileUrl || this.data.error) this.showControl(controlUrl, profile.recordMode, ipAddress);
    if (controlUrl) wx.setKeepScreenOn({ keepScreenOn: true });
    else if (firstVisit) this.openProfile();
  },

  onHide() {
    wx.setKeepScreenOn({ keepScreenOn: false });
  },

  retry() {
    if (!this.profileUrl) return;
    this.showControl(this.profileUrl, this.data.recordMode, this.data.ipAddress);
    wx.setKeepScreenOn({ keepScreenOn: true });
  },

  copyAddress() {
    copyBrowserLink(loadProfile());
  },

  showControl(controlUrl, recordMode, ipAddress) {
    this.profileUrl = controlUrl;
    const next = { controlUrl, configured: Boolean(controlUrl), error: '', recordMode, ipAddress, browserOnly: false };
    if (this.data.controlUrl && controlUrl) {
      // Changing just the fragment can leave the previous WebRTC session running.
      this.setData({ controlUrl: '' }, () => {
        if (this.profileUrl === controlUrl) this.setData(next);
      });
    } else {
      this.setData(next);
    }
  },

  onWebError({ detail = {} } = {}) {
    if (!this.data.controlUrl || (detail.src && detail.src.split('#')[0] !== this.data.controlUrl.split('#')[0])) return;
    this.setData({ controlUrl: '', error: webErrorMessage(detail, this.data.ipAddress) });
    wx.setKeepScreenOn({ keepScreenOn: false });
  },

  openProfile() {
    wx.switchTab({ url: '/pages/profile/profile' });
  },
});
