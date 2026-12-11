# 华美银行（East West Bank）：到期定期存款（CD）关闭

> 本文是 [SKILL.md](../../SKILL.md) 的站点案例，按需阅读。

## 0. 边界与风控

- **仅在到期 7 天宽限期内关闭**：动手前必须核对定期存款详情页的到期日与提示文案（如“如果需要关闭定期存款，关闭宽限期将在 7 天后结束”），确认**无提前支取罚金**；若页面出现任何提前支取罚金提示，立刻停止并通知用户。
- **登录与二次验证由用户本人完成**：不在对话中索要密码或验证码，保持有头浏览器并调 `request_human_input`，同时在对话中通知用户直接在浏览器完成登录。
- **敏感操作留痕与确认**：点击关闭或提交前核对定期存款尾号、转入账户尾号与转出金额；收尾后提醒用户在页面退出登录（非 `--ephemeral` 模式下登录态会留在共享 profile）。

## 1. 站点特征

| 项目 | 实测值 |
| --- | --- |
| 官网登录入口 | `https://www.eastwestbank.com/`（首页右侧有 Personal Banking 登录框） |
| 网银账户首页 | `https://online.eastwestbank.com/accountslanding` |
| 账户详情页 | `https://online.eastwestbank.com/accountsdetails` |
| 关闭定期存款页 | `https://online.eastwestbank.com/closeCD` |
| 会话超时页 | `https://online.eastwestbank.com/logout` |
| 关闭定期接口 | `DELETE https://mpp.eastwestbank.com/api/v1/user/accounts` |
| 前端特征 | React + MUI 单页应用；首页账户卡片可能在视口外，可用 `browserUse.getBrowserState({viewportExpansion:-1})` |

## 2. 推荐流程

1. **连接可见有头浏览器**
   - 若智能体运行在 Windows 隔离桌面（非 `Default`），先请用户在普通终端执行 `dsb server start`，后续所有命令加 `--no-auto-start`。
   - 中国大陆访问较慢，导航统一给足超时：
     ```bash
     dsb --timeout 120 -e 'await page.goto("https://www.eastwestbank.com/",{timeout:60000}); await browserUse.bringToFront()' --summary
     ```
2. **人工登录**
   - 调 `request_human_input`（带中文参数放 JSON 文件）并在对话中通知用户完成用户名、密码与二次验证。
3. **定位目标定期存款并核对宽限期与可用余额**
   - 用 `dsb --timeout 120 -e 'return (await browserUse.getBrowserState({viewportExpansion:-1})).data.text' --raw --sensitive` 读取全部账户（避免下方 CD 卡片因在视口外缺少索引）。
   - 用精确选择器点击目标 CD 卡片（例如 `div[role="button"][aria-label="Certificate of Deposit (<尾号>)"]`），再用 `wait_for_text` 等待 `关闭定期存款账户` 出现（交易记录与详情接口异步加载可能需 5~20 秒）。
   - 核对要点：
     - **目前余额**与**可用余额**是否一致（若刚入账一笔到期利息但尚未计入可用余额，通常表示日终批处理尚未完成）；
     - 页面明确提示处于 **7 天关闭宽限期**、无提前支取罚金。
4. **执行关闭并核验结果**
   - 点击 `关闭定期存款账户` → 在确认弹窗中点击 `是的，关闭定期存款账户`。
   - 若直接跳转成功页（显示“您已成功关闭您的定期存款 … 美元将转至您的账户”），或进入 `/closeCD` 选择收款账户后点 `下一步` 提交成功，均需用 `get_requests`（筛选 `/api/v1/user/accounts`）核实 `DELETE https://mpp.eastwestbank.com/api/v1/user/accounts` 返回 **HTTP 200**。
   - 点击 `知道了` 返回账户首页，最后执行 `dsb close` 解除控制并保留浏览器页面。

## 3. 实测常见坑

1. **美西午夜维护窗口返回 HTTP 503（`SYS099`）**
   - 华美银行总部在加州（美国太平洋时间 PST/PDT）。北京时间下午 16:00 左右对应美西午夜 00:00，常遇到核心系统日终批处理维护：页面顶部提示“系统正在维护中，请1小时后再试”，`DELETE /api/v1/user/accounts` 返回 `503` 与错误码 `SYS099`。
   - **处置**：绝不循环重试 `DELETE`；等待 1~2 小时后再试。维护结束后，此前尚未入可用余额的到期利息也会一并变为可用余额，避免漏转利息。
2. **等待期间会话超时登出**
   - 长时间无操作后访问 `/accountslanding` 会自动跳到 `/logout`（`We signed you out of your account`）。点击 `Sign in` 并再次通过 `request_human_input` + 对话通知用户重新登录即可。
3. **首页轮播图导致快照不稳定**
   - 官网首页 `https://www.eastwestbank.com/` 有自动轮播，刚打开时可能因样式属性变化导致 `snapshotConsistent:false`。此类无需点首页元素的场景可直接交由用户在登录框操作，或改用选择器而非索引。
