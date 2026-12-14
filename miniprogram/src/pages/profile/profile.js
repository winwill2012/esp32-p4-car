const { PROFILE_KEY, loadProfile, parseProfile, isIpAddress, canPreviewIp, copyBrowserLink } = require('../../control-url');

function displayProfile(profile) {
  return { profile, host: profile.origin.replace(/^https:\/\//, '') };
}

Page({
  data: {
    statusBar: 0,
    profile: {},
    host: '',
    dialog: '',
    server: '',
    ipInput: false,
    previewIp: false,
    error: '',
    recording: [
      { key: 'recordMode', icon: 'video', title: '录制模式', hint: '竖屏同时显示手机和小车视角' },
      { key: 'recordMic', icon: 'mic', title: '手机麦克风', hint: '录入环境声，同时暂停对讲' },
      { key: 'recordInternal', icon: 'sound', title: '手机内部声音', hint: '微信内仅支持录制车端声音' },
    ],
    controls: [
      { tilt: false, title: '默认', hint: '双摇杆控制油门和方向' },
      { tilt: true, title: '陀螺仪', hint: '摇杆控制油门，左右倾斜手机转向' },
    ],
  },

  onLoad() {
    const info = wx.getWindowInfo ? wx.getWindowInfo() : wx.getSystemInfoSync();
    this.setData({ statusBar: info.statusBarHeight || 0, previewIp: canPreviewIp() });
  },

  onShow() {
    this.setData(displayProfile(loadProfile()));
  },

  openDialog({ currentTarget }) {
    const server = this.data.host;
    this.setData({ dialog: currentTarget.dataset.dialog, server, ipInput: isIpAddress(server), error: '' });
  },

  closeDialog() {
    this.setData({ dialog: '', server: '', error: '' });
  },

  saveChanges(changes) {
    const profile = { ...this.data.profile, ...changes };
    try {
      wx.setStorageSync(PROFILE_KEY, profile);
    } catch (error) {
      wx.showToast({ title: '无法保存设置，请检查存储空间', icon: 'none' });
      this.setData({ profile: this.data.profile });
      return false;
    }
    this.setData(displayProfile(profile));
    return true;
  },

  onSwitch({ currentTarget, detail }) {
    this.saveChanges({ [currentTarget.dataset.key]: detail.value });
  },

  selectControls({ currentTarget }) {
    if (this.saveChanges({ tiltMode: currentTarget.dataset.tilt })) this.closeDialog();
  },

  onServerInput({ detail }) {
    this.setData({ server: detail.value, ipInput: isIpAddress(detail.value), error: '' });
  },

  paste() {
    wx.getClipboardData({
      success: ({ data }) => {
        if (this.data.dialog !== 'address') return;
        const { origin } = parseProfile(data);
        if (origin) this.setData({ server: origin.replace(/^https:\/\//, ''), ipInput: isIpAddress(origin), error: '' });
        else this.setData({ error: '剪贴板中没有可用的服务器地址。' });
      },
      fail: () => this.setData({ error: '无法读取剪贴板，请手动输入。' }),
    });
  },

  copyAddress() {
    const { origin } = parseProfile(this.data.server);
    if (origin) copyBrowserLink({ ...this.data.profile, origin });
  },

  saveAddress() {
    const result = parseProfile(this.data.server);
    if (result.error) {
      this.setData({ error: result.error });
      return;
    }
    if (isIpAddress(result.origin) && !this.data.previewIp) {
      this.setData({ ipInput: true });
      return;
    }
    if (!this.saveChanges(result)) return;
    this.closeDialog();
    wx.switchTab({ url: '/pages/drive/drive' });
  },
});
