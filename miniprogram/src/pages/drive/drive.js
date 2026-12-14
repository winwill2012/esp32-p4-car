const { loadProfile, createControlUrl } = require('../../control-url');

function webErrorMessage(detail) {
  const diagnostic = [detail.errMsg, detail.message, detail.errCode, detail.errorCode]
    .filter(value => typeof value === 'string' || typeof value === 'number')
    .join(' ');

  if (/业务域名|domain.*(?:list|valid|whitelist|allow)|not.*allowed.*domain/i.test(diagnostic)) {
    return '微信未放行这个服务器的域名。请在小程序后台添加并验证对应的业务域名。';
  }
  if (/certificate|\bssl\b|\btls\b|证书/i.test(diagnostic)) {
    return '服务器 HTTPS 连接失败。请联系管理员检查站点证书。';
  }
  if (/timeout|net::|network|超时|网络/i.test(diagnostic)) {
    return '暂时无法连接服务器。请检查网络后重试。';
  }
  return '请检查网络后重试。如果仍无法打开，请联系管理员确认小程序的业务域名配置。';
}

Page({
  data: { controlUrl: '', configured: false, error: '', recordMode: false },

  onShow() {
    const profile = loadProfile();
    const controlUrl = createControlUrl(profile);
    const firstVisit = this.profileUrl === undefined;
    if (controlUrl !== this.profileUrl || this.data.error) this.showControl(controlUrl, profile.recordMode);
    if (controlUrl) wx.setKeepScreenOn({ keepScreenOn: true });
    else if (firstVisit) this.openProfile();
  },

  onHide() {
    wx.setKeepScreenOn({ keepScreenOn: false });
  },

  retry() {
    this.showControl(this.profileUrl, this.data.recordMode);
  },

  showControl(controlUrl, recordMode) {
    this.profileUrl = controlUrl;
    const next = { controlUrl, configured: Boolean(controlUrl), error: '', recordMode };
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
    if (this.data.controlUrl) this.setData({ controlUrl: '', error: webErrorMessage(detail) });
  },

  openProfile() {
    wx.switchTab({ url: '/pages/profile/profile' });
  },
});
