<div align="center">

<img src="docs/assets/icon.svg" width="84" height="84" alt="HyperSearchPlus Icon" />

# hyper-search-plus（HyperOS 全局搜索增强）

**一站式重塑小米 HyperOS 全局搜索：Google 搜索引擎直达默认浏览器 + 拦截 H5 云联想 + 干掉云端推荐与广告 + 本地 Spotlight 推荐与 6 级前缀优先重排**

**简体中文** | [English](README.en.md)

[![License: Apache-2.0](https://img.shields.io/badge/License-Apache--2.0-blue.svg)](LICENSE)
[![Scope: QuickSearchBox](https://img.shields.io/badge/Scope-com.android.quicksearchbox-blue.svg)](#三步上手)
[![UI: HyperOS / Miuix Style](https://img.shields.io/badge/UI-HyperOS%20Light%2FDark-3482ff.svg)](#模块化设置与外观)
[![Offline CI](https://img.shields.io/badge/CI-Java%20%2B%20Hygiene-brightgreen.svg)](.github/workflows/ci.yml)

[解决什么问题](#解决什么问题) · [模块化设置与外观](#模块化设置与外观) · [三步上手](#三步上手) · [算法原理](#本地打分与分层规则) · [离线构建](#离线验证与构建)

</div>

---

## 解决什么问题

小米桌面下拉的全局搜索（`com.android.quicksearchbox`）保留了极佳的原生跟手模糊动效与本机私域搜索，但默认存在三大痛点：

1. **网页搜索被锁国内引擎 + 打字发云端联想**：国行版隐藏 Google 引擎，回车默认跳内置垃圾页，且每打一个字都往云端发 `/searchapi/gsSugword`。
2. **推荐栏充斥云推、广告和小游戏**：不按你的真实使用习惯推荐应用。
3. **搜索结果字母排序混乱**：云端热度压过字母前缀，比如输入 `in` 时 `Gemini` 反而排在 `Ingress` 前面。

**hyper-search-plus** 将原有的「Google 搜索引擎模块」与「本地智能推荐排序模块」合二为一，仅需激活一个模块、勾选一个作用域即可全部解决，且每个子功能都有独立运行时开关（关闭即零开销放行原厂逻辑）。

## 架构一览

<p align="center">
  <img src="docs/assets/architecture-overview.svg" alt="hyper-search-plus 架构图" width="100%" />
</p>

## 模块化设置与外观

设置界面参考 [Leekin2/XApps](https://github.com/Leekin2/XApps) 与 HyperOS 原生设置风格，支持 **跟随系统 / 浅色 / 深色** 三态主题即时切换、大标题页眉与圆角聚合卡片：

- **模块 1 · Google 网页搜索与联想拦截**
  - 默认切换为 Google 搜索引擎（内置 `dirty` 守卫，消除热循环写盘）
  - 回车用系统默认浏览器打开 Google 搜索（兼容 QSB `13.1.0+` 与旧版）
  - 本地拦截 `/searchapi/gsSugword` 云端热词联想，返回空 JSON 且零明文日志
- **模块 2 · 本地 Spotlight 推荐与搜索排序**
  - 替换云端应用推荐（近 14 天真实频次 + 衰减 + 时段/工作日 + 零耗电 Wi-Fi 场景）
  - 拦截推荐栏下载广告与小游戏插槽
  - 强制 6 级硬分层前缀优先重排
  - 可选关闭未读通知强行置顶、自定义 4 维权重与黑名单
- **实时诊断面板**：随时查看 Top-12 推荐打分明细、搜索重排轨迹与已拦截云联想次数。

## 三步上手

1. **安装并激活模块**：安装 `QsbSmartRank.apk`（桌面名称「全局搜索增强」），在 Vector / LSPosed 管理器中启用，作用域**只勾选全局搜索（`com.android.quicksearchbox`）**。
2. **授予本地使用记录权限（免 ADB，兼容 Android 17）**：打开「全局搜索增强」，点击顶部提示卡片中的**「去授予使用情况访问权限」**，在系统设置中为「全局搜索增强」开启权限即可（全局搜索通过调用方白名单受限的 `UsageStatsProvider` 离线同步本机启动记录；Android 16 及以下也可继续沿用 `appops` 授权）。授权后强行停止一次「搜索」生效。
3. **按需开关功能**：在「全局搜索增强」中按需开启/关闭 Google 搜索或本地推荐的各个子开关，点「保存并立即生效」即可。

## 本地打分与分层规则

- **推荐栏 4 维打分（100% 离线）**：最近使用（默认 35，36 小时半衰期）+ 14 天频次（默认 20）+ 24 小时环形时段/工作日（默认 25）+ 零耗电 Wi-Fi/被动定位场景（默认 20，绝不主动唤醒 GPS）。
- **搜索结果 6 级硬分层（每级相差 1000 分）**：`T6 完全匹配 > T5 标题前缀（in→Ingress） > T4 拼音/首字母前缀（wx→微信） > T3 词边界 > T2 标题子串（in→Gemini） > T1 弱包含`。

## 离线验证与构建

```bash
# 1. 运行 Java 算法单测（6 组）+ Python 脱敏与卫生门禁
make check

# 2. 本地构建 APK
mkdir -p .envs/config && cp .env.example .envs/config/build.env
chmod 600 .envs/config/build.env
ALLOW_NEW_KEYSTORE=1 ./build.sh
```

## 开源协议与免责声明

本项目采用 [Apache-2.0](LICENSE) 开源协议，详见 [NOTICE](NOTICE)。零网络权限、零明文搜索日志、不分发任何 OEM 专有 APK 或用户数据。
