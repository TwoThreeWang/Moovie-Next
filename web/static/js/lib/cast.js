// 播放页的投屏入口该用哪一种。纯函数，方便测试。
//
// - 'airplay'：苹果设备上的 Safari 有系统 AirPlay 选择器（webkitShowPlaybackTargetPicker）。
// - 'remote'：安卓上的 Chrome 一类浏览器有 Remote Playback API（video.remote），
//   能投到 Chromecast 和内置 Google Cast 的电视。
// - null：不显示投屏按钮。
//
// 桌面浏览器不显示：Chrome / Edge 菜单里自带"投放"，整个标签页都能投，保持原样。
// Safari 也有 video.remote，但它背后就是 AirPlay，用 AirPlay 按钮就够了，不重复显示。

/** @returns {'airplay' | 'remote' | null} */
export function castMode(video, userAgent) {
  if (typeof video?.webkitShowPlaybackTargetPicker === 'function') return 'airplay';
  if (video?.remote && typeof video.remote.prompt === 'function' && /Android/i.test(String(userAgent ?? ''))) return 'remote';
  return null;
}

/** video.remote.prompt() 失败时给用户看的说明；返回空字符串表示不用提示（比如用户自己关掉了设备列表）。 */
export function castErrorText(error) {
  const name = error?.name ?? '';
  if (name === 'NotAllowedError') return '';
  if (name === 'NotFoundError') return '暂未找到可投屏的设备';
  if (name === 'InvalidAccessError') return '视频已准备好，请点「选择设备」继续';
  if (name === 'NotSupportedError') return '浏览器或当前线路不支持投屏，请换一条线路再试';
  if (name === 'InvalidStateError') return '当前视频无法投屏，请检查浏览器的投屏设置';
  if (name === 'OperationError') return '设备列表正在打开，请稍后重试';
  return '未能连接电视，请检查网络后重试';
}

// 只在等待用户选设备时监听。不支持监听或初次返回 false，也允许直接打开系统列表。
export function watchCastDevices(remote, onChange) {
  let stopped = false;
  const watch = remote.watchAvailability?.((available) => {
    if (!stopped) onChange(available);
  });
  watch?.catch(() => {});
  return () => {
    stopped = true;
    watch?.then((id) => remote.cancelWatchAvailability(id)).catch(() => {});
  };
}
