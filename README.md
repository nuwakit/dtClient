# 大唐助手 (dtClient)

Anubis 链(链 ID 6714)多账号批量操作 Android 客户端:批量入场、批量领取竞技场奖励、统收释放(Vesting),私钥 AES-256-GCM 本机加密存储。

![主界面](docs/android-manual/images/01_main.png)

## 📖 使用说明

**完整图文说明书(新手向,15 张实机截图):[docs/android-manual/README.md](docs/android-manual/README.md)**

- [安装(真机 / 夜神模拟器)](docs/android-manual/README.md#1-安装)
- [认识主界面](docs/android-manual/README.md#2-认识主界面)
- [导入私钥](docs/android-manual/README.md#3-第一步导入私钥私钥管理)
- [三个批量按钮怎么用](docs/android-manual/README.md#5-核心三个批量按钮怎么用)
- [日志解读 / 改密 / 安全提醒 / FAQ](docs/android-manual/README.md#10-常见问题faq)

## 功能概览

| 入口 | 说明 |
| --- | --- |
| 批量入场 | 每号自付 90 FT 门票报名竞技场,授权不足自动补 approve(10000 FT),可领奖励优先抵扣,体力 12/日 |
| 批量领取 | 逐号领取 RewardLedger 竞技场奖励,无奖励自动跳过,重复跑不重领 |
| 统收释放 | 逐号领取 Vesting 共建释放(1 fLGNS = 5 FT,一期 180 天 / 二期 200 天,两期合并) |
| 私钥管理 | 分组 / 启用开关 / 拖动排序 / 修改加解密密码;密码仅内存使用不落盘 |
| 辅助菜单 | 分组、充值、转账、归集、拜师、共建、系统配置、日志管理 |

任务逐号串行执行,单号失败只记录不中断,已上链交易不回滚。

## 命令行姊妹工程

同一套链上口径与私钥加密格式(三端密文互通):

- **Python 版**:`DtClient_py`(工程内附新手 README)
- **Go 版**:`DtClient_go`(工程内附新手 README)

## 构建

```
gradlew assembleDebug
```

产物:`app/build/outputs/apk/debug/app-debug.apk`。调试安装见说明书第 1 章。

## ⚠️ 安全提醒

本工具不是硬件钱包:请勿存放大额资产私钥;Root 设备存在私钥被读取风险;加解密密码**忘记无法找回**,只能清空重导。详见说明书[第 9 章](docs/android-manual/README.md#9-安全提醒务必读一遍)。
