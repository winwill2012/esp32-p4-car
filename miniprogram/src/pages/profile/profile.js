const { PROFILE_KEY, loadProfile, parseProfile } = require('../../control-url');

Page({
  data: { server: '', configured: false, error: '', directOnly: false },

  onShow() {
    const profile = loadProfile();
    this.setData({
      server: profile ? profile.origin : '',
      configured: Boolean(profile),
      error: '',
      directOnly: Boolean(profile && profile.directOnly === true),
    });
  },

  onServerInput({ detail }) {
    this.setData({ server: detail.value, error: '' });
  },

  onDirectOnlyChange({ detail }) {
    this.setData({ directOnly: detail.value });
  },

  save() {
    const profile = parseProfile(this.data.server, loadProfile());
    if (profile.error) {
      this.setData({ error: profile.error });
      return;
    }

    try {
      wx.setStorageSync(PROFILE_KEY, { ...profile, directOnly: this.data.directOnly });
    } catch (error) {
      this.setData({ error: '无法保存配置，请检查小程序的存储空间。' });
      return;
    }
    this.setData({ server: profile.origin, configured: true, error: '' });
    wx.switchTab({ url: '/pages/drive/drive' });
  },
});
