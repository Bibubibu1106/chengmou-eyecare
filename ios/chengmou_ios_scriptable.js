// Variables used by Scriptable.
// These must be at the very top of the file. Do not edit.
// icon-color: teal; icon-glyph: eye;
/**
 * 澄眸 (ChengMou) · iOS / iPadOS 快捷指令与 Scriptable 联动脚本
 * 用法（iPhone / iPad 实现跨端累计 + 自动强制锁屏黑屏）：
 * 1. 打开 iOS 自带「快捷指令 (Shortcuts)」-> 底部「自动化」-> 新建个人自动化
 * 2. 选择「App」-> 勾选常用 App（如微信、小红书、B站、抖音、Safari 等）-> 选择「已打开」且「立即运行」
 * 3. 添加动作「运行 Scriptable 脚本」（或直接用「获取 URL 内容」请求 Gist）：
 *    - 脚本会自动向云端上报 iPhone/iPad 当前用眼时间片，并计算「手机 + 平板 + 电脑」去重合并后的累计用眼分钟数
 *    - 当返回值 needLockScreen == true 时，快捷指令紧接着执行系统原生动作【锁定屏幕 (Lock Screen)】+【显示通知】，立即黑屏锁机提醒远眺！
 */

const PROVIDER = "github"; // 可改为 "gitee"
const GIST_TOKEN = "在此填入你的GitHub或Gitee_Token";
const GIST_ID = "在此填入你的Gist_ID";
const DEVICE_ID = Device.isPad() ? "ios_ipad" : "ios_iphone";
const DEVICE_NAME = Device.isPad() ? "iPad 平板" : "iPhone 手机";
const GIST_FILENAME = "chengmou_eyecare_sync_v1.json";
const SLICE_SECONDS = 30;

async function syncAndCheckEyeCare() {
  const nowMs = Date.now();
  const curSlot = Math.floor(nowMs / 1000 / SLICE_SECONDS);
  const cutoff = curSlot - 360;

  const isGitee = PROVIDER === "gitee";
  const getUrl = isGitee
    ? `https://gitee.com/api/v5/gists/${encodeURIComponent(GIST_ID)}?access_token=${encodeURIComponent(GIST_TOKEN)}&_t=${nowMs}`
    : `https://api.github.com/gists/${encodeURIComponent(GIST_ID)}?_t=${nowMs}`;

  const req = new Request(getUrl);
  req.headers = { Accept: "application/json" };
  if (!isGitee) req.headers["Authorization"] = `Bearer ${GIST_TOKEN}`;

  let store = {
    schemaVersion: 1,
    config: { workLimitMinutes: 30, breakDurationSeconds: 60, naturalRestMinutes: 5, snoozeMinutes: 5 },
    lastResetAt: 0,
    snoozeUntil: 0,
    devices: {}
  };

  try {
    const gistObj = await req.loadJSON();
    if (gistObj.files && gistObj.files[GIST_FILENAME] && gistObj.files[GIST_FILENAME].content) {
      store = Object.assign(store, JSON.parse(gistObj.files[GIST_FILENAME].content));
    }
  } catch (e) {}

  // 记录当前 iPhone/iPad 活跃时间片
  if (!store.devices[DEVICE_ID]) {
    store.devices[DEVICE_ID] = { name: DEVICE_NAME, lastSeen: nowMs, slices: [] };
  }
  const selfDev = store.devices[DEVICE_ID];
  selfDev.name = DEVICE_NAME;
  selfDev.lastSeen = nowMs;
  const selfSet = new Set((selfDev.slices || []).filter((s) => s >= cutoff));
  selfSet.add(curSlot);
  selfDev.slices = Array.from(selfSet).sort((a, b) => a - b);

  // 去重合并所有设备的时间片
  const resetSlot = Math.floor((store.lastResetAt || 0) / 1000 / SLICE_SECONDS);
  const naturalGap = Math.max(2, Math.round(((store.config.naturalRestMinutes || 5) * 60) / SLICE_SECONDS));
  const unionSet = new Set();

  Object.keys(store.devices || {}).forEach((id) => {
    const d = store.devices[id];
    if (d && Array.isArray(d.slices)) {
      d.slices.forEach((s) => {
        if (s >= resetSlot) unionSet.add(s);
      });
    }
  });

  const sorted = Array.from(unionSet).sort((a, b) => a - b);
  let startIdx = 0;
  for (let i = sorted.length - 1; i > 0; i--) {
    if (sorted[i] - sorted[i - 1] >= naturalGap) {
      startIdx = i;
      break;
    }
  }

  const activeSeconds = (sorted.length - startIdx) * SLICE_SECONDS;
  const limitSeconds = (store.config.workLimitMinutes || 30) * 60;
  const needLockScreen = activeSeconds >= limitSeconds && nowMs >= (store.snoozeUntil || 0);

  // 回写 Gist
  try {
    const patchUrl = isGitee
      ? `https://gitee.com/api/v5/gists/${encodeURIComponent(GIST_ID)}`
      : `https://api.github.com/gists/${encodeURIComponent(GIST_ID)}`;
    const pReq = new Request(patchUrl);
    pReq.method = "PATCH";
    pReq.headers = { "Content-Type": "application/json;charset=UTF-8" };
    if (!isGitee) pReq.headers["Authorization"] = `Bearer ${GIST_TOKEN}`;
    const body = {
      files: { [GIST_FILENAME]: { content: JSON.stringify(store) } }
    };
    if (isGitee) body.access_token = GIST_TOKEN;
    pReq.body = JSON.stringify(body);
    await pReq.loadString();
  } catch (e) {}

  if (needLockScreen) {
    const n = new Notification();
    n.title = "澄眸 · 已累计观看屏幕 " + store.config.workLimitMinutes + " 分钟";
    n.body = "请看向 6 米外远处放松眼睛 " + store.config.breakDurationSeconds + " 秒后再解锁屏幕";
    n.schedule();
  }

  const result = {
    needLockScreen,
    activeMinutes: Math.round(activeSeconds / 60),
    workLimitMinutes: store.config.workLimitMinutes,
    breakDurationSeconds: store.config.breakDurationSeconds
  };

  Script.setShortcutOutput(JSON.stringify(result));
  Script.complete();
}

await syncAndCheckEyeCare();
