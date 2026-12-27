---
title: A2UI
en_link: /dev/en/integration/protocol/a2ui
---

## 什么是 A2UI

**A2UI（Agent-to-User Interface）** 是一项由 Google 开源的声明式生成式 UI（Generative UI）协议，参考 [A2UI 官方文档](https://a2ui.org/quickstart/)。与直接生成原始 HTML、CSS 或可执行脚本（容易带来安全风险与样式割裂）不同，A2UI 让智能体只输出**声明式的 JSON 消息**，再由客户端渲染器将其直接映射为应用自身的原生组件（如 React、Angular、Lit、Flutter、SwiftUI、Jetpack Compose），从而安全、原生且风格一致地呈现在页面中。

典型使用场景包括：查询结果与状态卡片展示、列表与多标签页组织、结构化表单信息收集以及 HITL（Human-in-the-Loop）人工确认。

## 核心概念

| 概念 | 说明 |
| --- | --- |
| **Surface** | 屏幕上一块由 A2UI 渲染器托管的独立 UI 区域或画布，由 `surfaceId`（在 AgentScope 中由服务端生成如 `s-xxxxxxxx`）唯一标识。Agent 通过 `createSurface`、`deleteSurface` 等消息管理其生命周期，使多个交互面板互不干扰地共存 |
| **Component** | 组成界面的声明式视觉单元（如 `Column`、`Text`、`Button`），通过 `updateComponents` 下发。组件采用扁平数组组织，属性与 `component` 同级，通过 `id` 引用建立父子层级，且必须包含一个 `id: "root"` 的根节点 |
| **Data Model 与数据绑定** | 将 **UI 结构**（组件）与 **应用状态**（数据）彻底分离。Surface 在客户端维护一份本地 JSON 数据模型，组件通过路径绑定（如 `{"@path": "/..."}` 或 `${/...}`）读取数据；用户编辑输入会实时更新本地数据模型，Agent 也可通过 `updateDataModel` 推送最新状态 |
| **Catalog（`catalog.json`）** | Agent 与客户端渲染器之间共享的契约文档，定义了允许使用的 **Components**（组件词汇表）、**Functions**（如格式化与校验函数）以及 **Instructions**（模型编写指南），同时在服务端充当校验白名单，确保 Agent 只输出客户端可原生渲染的组件 |
| **Envelope** | AgentScope 对 A2UI v1.0 消息序列的传输信封 `{"messages": [...]}`，直接作为工具结果文本输出给前端渲染器 |

## Envelope 结构（A2UI v1.0）

AgentScope A2UI 扩展遵循官方 **A2UI v1.0** 协议格式。顶层 Envelope 为 `{"messages": [...]}`，每条消息形如 `{"version": "1.0", "<operation>": {...}}`：

- **首次创建 Surface**：发送 `createSurface`，携带 `surfaceId`、`catalogId`、扁平 `components` 数组以及可选的初始 `dataModel`。
- **更新已有 Surface**：发送 `updateComponents` 替换组件树；若携带了新的 `dataModel`，紧随一条 `updateDataModel` 消息。

### 最小示例

```json
{
  "messages": [
    {
      "version": "1.0",
      "createSurface": {
        "surfaceId": "s-a1b2c3d4",
        "catalogId": "https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json",
        "components": [
          {
            "id": "root",
            "component": "Card",
            "child": "content-col"
          },
          {
            "id": "content-col",
            "component": "Column",
            "children": ["title", "status-text"]
          },
          {
            "id": "title",
            "component": "Text",
            "text": "订单状态",
            "variant": "h3"
          },
          {
            "id": "status-text",
            "component": "Text",
            "text": {"path": "/status"}
          }
        ],
        "dataModel": {
          "status": "订单 O2024001 已发货。"
        }
      }
    }
  ]
}
```

<Note>
  `surfaceId` 由服务端注册表按会话与序号确定性生成（`s-` + SHA-1 前 8 位），主模型与渲染子 Agent 均无需手动生成或猜测 `surfaceId`。
</Note>

## 内置 Basic Catalog 组件

扩展默认内置官方 A2UI v1.0 **Basic Catalog**（官方 `catalogId` 为 `https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json`，共 18 个标准组件）：

| 类别 | 组件 |
| --- | --- |
| **布局与容器** | `Row`、`Column`、`List`、`Card`、`Tabs`、`Modal`、`Divider` |
| **展示与媒体** | `Text`、`Image`、`Icon`、`Video`、`AudioPlayer` |
| **交互与表单** | `Button`、`TextField`、`CheckBox`、`ChoicePicker`、`Slider`、`DateTimeInput` |

<Tip>
  如果前端只实现了部分组件，或业务场景不需要全部组件，可通过 `A2uiConfig.builder().catalogComponents(...)` 将 Catalog 裁剪为指定白名单。裁剪后会同步缩小子 Agent 提示词中的组件指南与服务端校验白名单。
</Tip>

## 工作原理：主模型与 UI DSL 隔离

为了让主对话模型专注于业务逻辑而不被复杂的 UI Schema 干扰，`A2uiMiddleware` 采用 **「主 Agent 提意图 + 专用子 Agent 编排校验」** 的两段式架构：

1. **主 Agent 仅感知高层入口**：挂载 `A2uiMiddleware` 后，主 Agent 的工具集中只会注册 `a2ui_render`（接收自然语言 `description`、可选 `context` 和 `force`）和 `ask_user_question`（结构化提问），完全不暴露组件 DSL。
2. **专用渲染子 Agent（`A2uiRenderManager`）**：每次调用 `a2ui_render` 时，框架会创建一个一次性的独立 `ReActAgent`（不挂载 `A2uiMiddleware`，避免递归），其私有工具集仅包含内部提交工具 `a2ui_present`（当 `catalogInPrompt=false` 时额外包含 `a2ui_catalog`）。
3. **自动规范化与 Schema 闭环校验**：子 Agent 提交组件树后，依次经过树形扁平化（`A2uiTreeNormalizer`，兼容嵌套/扁平/字符串等格式）、JSON Schema 逐组件校验、图可达性校验（唯一 `root`、无悬空引用、无孤立节点、组件数上限检查）以及数据绑定指针校验。若校验失败，错误信息会直接返回给子 Agent 在其 ReAct 循环内自我修正并重提。
4. **同轮幂等与记忆压缩**：
   - **同轮防重**：同一轮对话中若已成功交付过 Surface，主模型重复调用 `a2ui_render`（未传 `force=true`）将直接返回已交付的 Envelope，并在 `root.metadata.extensions.agentscopeNote` 中附带 `NO-OP` 提示，避免重复渲染浪费耗时。
   - **展示与记忆分离**：完整的 Envelope JSON 会保留在会话持久化与事件流中；但在送入后续轮次模型推理时，`A2uiMiddleware` 会将历史 `a2ui_render` 结果自动摘要为简短文本（如 `Displayed a new A2UI surface s-xxxxxxxx (...)`），节省上下文并防止模型将 JSON 复述给用户。

## 快速开始

### 1. 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-a2ui</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

### 2. 在 Agent 中挂载 `A2uiMiddleware`

使用默认配置挂载即可开箱使用（默认使用内置 Basic Catalog，复用宿主 Agent 的模型执行渲染，且 `ask_user_question` 默认使用 `plain` 模式）：

```java
import io.agentscope.extensions.a2ui.A2uiConfig;
import io.agentscope.extensions.a2ui.A2uiMiddleware;
import io.agentscope.harness.agent.HarnessAgent;

HarnessAgent agent = HarnessAgent.builder()
        .name("assistant")
        .model(mainModel)
        .middleware(new A2uiMiddleware())
        .build();
```

如果希望用更轻量或专用的模型负责 UI 生成，或自定义组件白名单与 `ask_user_question` 默认模式，可以在构造 `A2uiMiddleware` 时传入 `A2uiConfig` 与 `renderModel`：

```java
A2uiConfig config = A2uiConfig.builder()
        .maxComponents(40)
        .catalogComponents("Column", "Row", "Card", "Text", "List", "Button")
        .askUserQuestionA2ui(true)
        .appendPreference("优先使用简洁卡片布局，关键指标放在顶部。")
        .build();

HarnessAgent agent = HarnessAgent.builder()
        .name("assistant")
        .model(mainModel)
        .middleware(new A2uiMiddleware(config, fastUiModel))
        .build();
```

## 配置说明（`A2uiConfig`）

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `catalogResource` | 内置 Basic Catalog | Catalog 来源，支持 classpath 路径、`http(s)` URL 或本地文件路径；默认加载内置的官方 1.0 Basic Catalog（`a2ui/v1_0/catalogs/basic/catalog.json`）；远程/文件不可达时回退内置 Catalog，classpath 缺失则快速失败 |
| `catalogId` | `https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json` | 覆盖 Catalog 文档声明的 `catalogId`（默认使用文档自身声明的官方 1.0 Catalog 地址） |
| `catalogComponents` | `null`（全量） | 组件白名单，同时作用于子 Agent 提示词指南与校验器（需保留 `Row`、`Column`、`Card`、`List`、`Text` 等基础布局组件） |
| `catalogInPrompt` | `true` | 是否直接将组件指南注入渲染子 Agent 的系统提示词；设为 `false` 时改为通过 `a2ui_catalog` 工具按需读取 |
| `maxComponents` | `50` | 单个 Surface 允许的最大组件数量 |
| `surfacePersistEnabled` | `true` | 是否通过 `AgentStateStore` 持久化会话级 Surface 注册表（key 为 `a2ui_surfaces`） |
| `renderPrompt` | `null`（内置提示词） | 覆盖渲染子 Agent 的默认系统提示词 |
| `renderMaxIters` | `6` | 单次渲染子 Agent 的最大 ReAct 迭代轮数 |
| `renderTimeout` | `90s` | 单次渲染的墙钟超时预算，超时后自动中断子 Agent 并返回最后一次校验拒绝原因 |
| `appendPreference` | `null` | 追加到宿主 Agent 与渲染子 Agent 系统提示词的全局 UI 偏好（仅传入静态配置文本，勿拼接用户输入） |
| `askUserQuestionA2ui` | `false` | `ask_user_question` 未显式指定 `mode` 时的默认输出形态：`false` 默认返回 `{"questions":[...]}` 纯 JSON，`true` 默认返回 A2UI 表单 Envelope |
| `returnDirect` | `false` | 设为 `true` 时，为 `a2ui_render` 开启 `returnDirect = true`：渲染成功后跳过主模型收尾推理，直接将生成的 Envelope 作为闭合 `ASSISTANT` 消息输出 |

### 远程与本地 Catalog 加载行为（`catalogResource`）

- 支持 `http://`、`https://` 远程 URL、`file:`/本地文件路径以及 `classpath:` 资源路径；未配置时默认使用扩展内置的官方 Basic Catalog（`a2ui/v1_0/catalogs/basic/catalog.json`）。
- 远程 HTTP(S) 请求在构造 `A2uiMiddleware` 时同步拉取一次并缓存（连接与读取超时均为 5 秒，要求返回 `200`）；若远程或本地文件不可达，会记录告警日志并自动回退到内置 Basic Catalog；若返回内容不是合法的 Catalog JSON（如缺少 `components`），则会快速失败。

### 自定义子模型提示词

渲染子 Agent 的提示词支持三种定制方式：

- **覆盖基础提示词（`renderPrompt`）**：替换默认的 `A2uiRenderManager.DEFAULT_RENDER_PROMPT`（也可在 `DEFAULT_RENDER_PROMPT` 基础上拼接自定义规则）。即使覆盖了 `renderPrompt`，框架仍会自动在末尾追加 Catalog 指南、`maxComponents` 组件上限说明以及 `appendPreference` 偏好块，确保协议约束不丢失。
- **追加全局 UI 偏好（`appendPreference`）**：在不重写默认提示词的前提下，以多行列表形式同时追加到宿主 Agent 与渲染子 Agent 的系统提示词中（仅传入静态配置文本，勿拼接用户输入）。
- **Catalog 内置指令（`instructions`）**：若使用自定义 `catalogResource`，JSON 文档中的 `instructions` 字段会自动拼入渲染子 Agent 的 Catalog 指南，用于约束特定业务组件的选用与字段规范。

## 信息展示（`a2ui_render`）

当模型需要将结构化信息渲染为界面时，会自动调用 `a2ui_render`：

| 参数 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `description` | string | 是 | 对目标 UI 的完整自然语言描述（用途、分区、字段及需展示的数据） |
| `context` | string | 否 | 补充业务数据（记录、数值、历史回答等） |
| `force` | boolean | 否 | 仅当用户明确要求重绘不同界面时设为 `true`，否则同轮重复调用会幂等返回当前 Surface |

## HITL 结构化提问（`ask_user_question`）

当需要向用户收集输入并暂停等待回答时，Agent 会调用 `ask_user_question`。该工具支持以下问题控件类型：`text`、`textarea`、`select`、`multi_select`、`radio`、`checkbox`、`confirm`，并在校验通过后抛出 `ToolSuspendException` 挂起工具调用，等待前端回传答案 JSON 恢复执行。

### 运行时双模切换

在挂载 `A2uiMiddleware` 时，`ask_user_question` 默认使用 `plain` 模式（由 `A2uiConfig#askUserQuestionA2ui` 控制默认值，默认 `false`），同时支持模型在运行时通过可选参数 `mode` 按需切换：

- **`mode="plain"`（默认）**：直接挂起轻量 `{"questions": [...]}` JSON（不含 `messages`），适合快速单选、多选或确认卡片；用户提交后回传 `{ "<id>": <answer> }`（`multi_select` 为字符串数组、`checkbox` 为布尔值，其余为字符串）即可恢复执行。
- **`mode="a2ui"`**：将问题列表编译为绑定 `/answers/<id>` 的完整 A2UI 表单 Envelope，适合多字段结构化表单。提交按钮触发 `action.event`（`name: "submit"`），其 `context` 包含 `answers` 与可选的 `multiSelect`（多选题 `id` 列表）；由于 Basic Catalog 中单选 `ChoicePicker`（`variant: "mutuallyExclusive"`）在数据模型中仍以单元素数组保存，回传恢复数据前需保留 `context.multiSelect` 中的数组值，其余单选字段若为单元素数组则解包为单个字符串。

### 独立纯文本模式（`ClarificationMiddleware`）

如果业务完全不需要 `a2ui_render`、只需要纯文本提问卡片，也可以单独挂载 `ClarificationMiddleware`（此时 `ask_user_question` 仅支持 `plain` 模式，不暴露 `mode` 参数）：

```java
// 仅启用纯文本提问卡片，不引入 A2UI 渲染流水线
HarnessAgent agent = HarnessAgent.builder()
        .name("assistant")
        .model(mainModel)
        .middleware(new ClarificationMiddleware())
        .build();
```

<Warning>
  前端渲染器必须支持所配置 Catalog 中的组件。若通过 `catalogResource` 加载了自定义 Catalog 扩展组件，需确保前端也实现了对应组件的渲染逻辑；基础 Catalog 与自定义 Catalog 混用时，服务端会自动为跨 Catalog 组件补充其所属的 `catalogId`。
</Warning>

## 前端接入

前端通常引入 **AG-UI 客户端**（接收后端 SSE 事件流与回传恢复数据）和对应技术栈的 **A2UI 渲染器**（内置 Basic Catalog 组件实现与 Surface 状态机，直接消费 `messages` 数组）。

以 React 应用为例：

```bash
npm install @ag-ui/client @a2ui/react
```

不同前端技术栈可选用对应的官方或生态渲染器（更多渲染器与最新兼容版本可参考 [a2ui.org](https://a2ui.org)）：

| 框架 / 平台 | 渲染器 | 说明 |
| --- | --- | --- |
| **React** | `@a2ui/react` | 官方 React 渲染器（基于 `@a2ui/web_core`） |
| **Angular** | `@a2ui/angular` | 官方 Angular 渲染器 |
| **Lit / Web Components** | `@a2ui/lit` | 官方轻量 Web Components 渲染器（框架无关，可嵌入 Vue 等其他 Web 框架） |
| **Flutter** | `a2ui_flutter` | 官方跨平台渲染器（移动端 / 桌面端 / Web） |
| **iOS / Android** | `SwiftUI` / `Jetpack Compose` | 原生移动端渲染支持 |
| **CopilotKit（React）** | `@copilotkit/a2ui-renderer` | CopilotKit 生态提供的 A2UI 渲染适配器 |

<Tip>
  如果前端仅注册了 Basic Catalog 中的部分组件，或额外扩展了自定义组件，可通过 `A2uiConfig.builder().catalogComponents(...)` 或 `catalogResource(...)` 让后端生成能力与前端渲染器保持一致。
</Tip>

## 实战案例：扩展自定义业务组件

当内置的 18 个 Basic Catalog 组件不足以表达业务形态（例如数据可视化图表、电商/外卖卡片）时，可以采用 **「后端自定义 Catalog JSON + 前端 `@a2ui/react` 双 Catalog 分流」** 的方式扩展组件：

- 后端通过 `A2uiConfig.builder().catalogResource("classpath:a2ui/custom-catalog.json").build()` 加载自定义 Catalog；框架会将其**叠加**在内置 Basic Catalog 之上，基础组件依然可用，生成的 Envelope 会为不同归属的组件自动标上对应的 `catalogId`。
- 前端保留官方 `basicCatalog` 处理基础组件，同时用 `createComponentImplementation` 与 `new Catalog(...)` 注册自定义组件，交给 `MessageProcessor` 按组件 `catalogId` 分流渲染。

下面以两个典型场景为例说明具体做法。

### 实践一：引入 ECharts 渲染折线图与柱状图

当 Agent 需要展示趋势或对比类数据时，可以在自定义 Catalog 中引入 `LineChart` 与 `BarChart`，底层由前端 `echarts` 渲染：

1. **后端 Catalog 定义（`custom-catalog.json`）**：在 `components` 中声明 `LineChart` 和 `BarChart`（包含 `title`、`points: [{label, value}]`、`unit`、`color`、`height`、`smooth` / `showArea` 等属性），并在 `instructions` 中约束「仅使用真实数值、不编造数据，用 `title` 标明指标、用 `unit` 标明单位」。

```json
{
  "catalogId": "example:a2ui/custom",
  "protocolVersion": "1.0",
  "instructions": "Use LineChart for trends and BarChart for category comparisons. Never fabricate points.",
  "components": {
    "LineChart": {
      "type": "object",
      "description": "ECharts line chart for trends over ordered labels.",
      "properties": {
        "component": { "const": "LineChart" },
        "title": { "$ref": "common_types.json#/$defs/DynamicString" },
        "points": {
          "type": "array",
          "items": {
            "type": "object",
            "properties": {
              "label": { "type": "string" },
              "value": { "type": "number" }
            },
            "required": ["label", "value"]
          }
        },
        "unit": { "type": "string" },
        "smooth": { "type": "boolean" },
        "showArea": { "type": "boolean" }
      },
      "required": ["component", "points"]
    }
  }
}
```

2. **前端安装并注册 ECharts 组件（React）**：

```bash
npm install echarts @a2ui/react @a2ui/web_core
```

在前端 Catalog 中用 `createComponentImplementation` 将 `LineChart` / `BarChart` 映射到封装了 `echarts` 的组件（如 `EChartsChart`），并导出自定义 `Catalog` 与官方 `basicCatalog` 一起注册给 `MessageProcessor`：

```tsx
import { Catalog, createComponentImplementation } from '@a2ui/react';
import { BASIC_FUNCTIONS, DynamicStringSchema } from '@a2ui/web_core/v1_0';
import { z } from 'zod';
import { EChartsChart } from './charts/EChartsChart';

const LineChart = createComponentImplementation(
  {
    name: 'LineChart',
    schema: z.object({
      title: DynamicStringSchema.optional(),
      points: z.array(z.object({ label: z.string(), value: z.number() })),
      unit: z.string().optional(),
      smooth: z.boolean().optional(),
      showArea: z.boolean().optional(),
    }),
  },
  ({ props }) => (
    <EChartsChart
      kind="line"
      title={props.title}
      points={props.points ?? []}
      unit={props.unit}
      smooth={props.smooth}
      showArea={props.showArea}
    />
  ),
);

export const customCatalog = new Catalog('example:a2ui/custom', '1.0', [LineChart], BASIC_FUNCTIONS);
```

### 实践二：复刻「千问 App 点外卖」多轮交互

点外卖类应用通常包含「门店推荐列表」和「订单确认卡片」两阶段交互，适合拆成两个高内聚业务组件并与交互动作（`onAction`）联动：

1. **设计两个业务组件**：
   - **`TakeoutStoreList`（门店推荐横向卡片）**：接收 `title` 和 `stores`（门店名称 `name`、`logo`、标签 `badges`、评分 `rating`、起送价 `minOrder`、预计送达 `eta`、推荐菜品 `items`、布局 `layout` 以及按钮 `actionText` / `actionValue`）。
   - **`TakeoutOrderCard`（下单确认卡片）**：接收门店 `shop`、已选菜品 `items`（含规格 `spec`、单价 `price`、数量 `qty`）、费用与配送信息行 `rows`（支持 `tone: "normal" | "discount" | "total"` 及可点击行 `clickable`）以及最多 2 个操作按钮 `actions`（支持 `kind: "primary" | "ghost"` 与支付图标）。
2. **在后端 Catalog 中约束生成边界**：
   - 在 `instructions` 中明确禁止渲染子 Agent 编造不存在的门店地址、配送费或送达时间；缺少真实商户数据时可省略 `stores` 展示前端默认演示卡片。
   - 若当前 Agent 专注于外卖场景，可通过 `catalogComponents` 仅保留基础排版组件与外卖组件，降低子 Agent 误选其他组件的概率：

```java
A2uiConfig config = A2uiConfig.builder()
        .catalogResource("classpath:a2ui/takeout-catalog.json")
        .catalogComponents(
                "Column", "Row", "Card", "Text", "Button",
                "TakeoutStoreList", "TakeoutOrderCard")
        .build();
```

3. **串联前端动作回调实现多轮点单闭环**：
   - 在前端注册 `TakeoutStoreList` 和 `TakeoutOrderCard` 时，通过宿主上下文（`React Context`）将 `onAction` 回调传入组件。
   - 当用户点击门店卡片上的「进店逛逛」或订单卡上的「立即支付」时，前端把按钮绑定的 `actionValue` 作为新一轮用户消息发回 Agent；Agent 结合上下文继续调用 `a2ui_render` 生成下一阶段的下单确认卡片或结果反馈，完成「推荐门店 → 选品确认 → 提交支付」的完整闭环。

### 实践三：离线业务定制组件（`TakeoutStoreComponent` & `TakeoutOrderCard`）

在实践二的基础上，如果希望进一步**减少模型输出体积、避免模型重复序列化或编造明细数据**（例如菜单、价格、配送费直接由前端本地离线数据或前端业务接口实时拉取），可以让后端 A2UI Catalog 只声明轻量的业务参数（如 `userId`、`sellerId`），由前端直接实现并导出 `TakeoutStoreComponent` 和 `TakeoutOrderCard`，并将参数透传到组件 `props` 中。

若这些参数始终由模型直接传入字面量、无需绑定 `dataModel`，Schema 中不需要引用 `common_types.json#/$defs/DynamicString`，直接使用普通的 `"type": "string"` 即可：

1. **后端 Catalog 定义（直接声明基础字符串参数）**：

```json
{
  "catalogId": "example:a2ui/takeout-offline",
  "protocolVersion": "1.0",
  "instructions": "Only pass userId and sellerId to TakeoutStoreComponent or TakeoutOrderCard. Never serialize full menus or prices.",
  "components": {
    "TakeoutStoreComponent": {
      "type": "object",
      "description": "Offline takeout store card resolved by the frontend using userId and sellerId.",
      "properties": {
        "component": { "const": "TakeoutStoreComponent" },
        "userId": { "type": "string", "description": "Current user ID" },
        "sellerId": { "type": "string", "description": "Merchant / seller ID" },
        "keyword": { "type": "string", "description": "Optional search keyword" }
      },
      "required": ["component", "userId"]
    },
    "TakeoutOrderCard": {
      "type": "object",
      "description": "Offline takeout order card resolved by the frontend using userId and sellerId.",
      "properties": {
        "component": { "const": "TakeoutOrderCard" },
        "userId": { "type": "string", "description": "Current user ID" },
        "sellerId": { "type": "string", "description": "Merchant / seller ID" },
        "orderId": { "type": "string", "description": "Optional order ID" }
      },
      "required": ["component", "userId", "sellerId"]
    }
  }
}
```

2. **前端实现并导出纯离线组件**：在前端独立实现并导出 `TakeoutStoreComponent` 和 `TakeoutOrderCard`（组件内部根据 `userId`、`sellerId` 从本地离线数据或前端接口获取门店、菜品与订单明细）：

```tsx
// takeout/TakeoutStoreComponent.tsx
export interface TakeoutStoreComponentProps {
  userId: string;
  sellerId?: string;
  keyword?: string;
  onAction?: (message: string) => void;
}

export function TakeoutStoreComponent({
  userId,
  sellerId,
  keyword,
  onAction,
}: TakeoutStoreComponentProps) {
  // 根据 userId / sellerId / keyword 读取本地离线数据或发起前端请求
  return <div>...</div>;
}

// takeout/TakeoutOrderCard.tsx
export interface TakeoutOrderCardProps {
  userId: string;
  sellerId: string;
  orderId?: string;
  onAction?: (message: string) => void;
}

export function TakeoutOrderCard({
  userId,
  sellerId,
  orderId,
  onAction,
}: TakeoutOrderCardProps) {
  // 根据 userId / sellerId / orderId 渲染本地离线订单或实时拉取订单状态
  return <div>...</div>;
}
```

3. **在前端 Catalog 中注册并透传 `props`**：通过 `createComponentImplementation` 将导出的两个组件注册到自定义 `Catalog`，直接把 `props.userId`、`props.sellerId` 等参数透传给组件：

```tsx
import { Catalog, createComponentImplementation } from '@a2ui/react';
import { BASIC_FUNCTIONS } from '@a2ui/web_core/v1_0';
import { z } from 'zod';
import { TakeoutStoreComponent } from './takeout/TakeoutStoreComponent';
import { TakeoutOrderCard } from './takeout/TakeoutOrderCard';

const TakeoutStoreImpl = createComponentImplementation(
  {
    name: 'TakeoutStoreComponent',
    schema: z.object({
      userId: z.string(),
      sellerId: z.string().optional(),
      keyword: z.string().optional(),
    }),
  },
  ({ props }) => (
    <TakeoutStoreComponent
      userId={props.userId}
      sellerId={props.sellerId}
      keyword={props.keyword}
    />
  ),
);

const TakeoutOrderImpl = createComponentImplementation(
  {
    name: 'TakeoutOrderCard',
    schema: z.object({
      userId: z.string(),
      sellerId: z.string(),
      orderId: z.string().optional(),
    }),
  },
  ({ props }) => (
    <TakeoutOrderCard
      userId={props.userId}
      sellerId={props.sellerId}
      orderId={props.orderId}
    />
  ),
);

export const takeoutOfflineCatalog = new Catalog(
  'example:a2ui/takeout-offline',
  '1.0',
  [TakeoutStoreImpl, TakeoutOrderImpl],
  BASIC_FUNCTIONS,
);
```

<Tip>
  这种离线业务定制组件模式的优势在于：**前端可以直接复用现有的原生业务校验逻辑、状态管理与 RESTful 接口**，无需为了配合智能体而对既有业务接口或前端组件做额外改造和适配；同时显著减少模型生成的 JSON 体积，避免价格、库存等敏感或实时数据在模型侧失真。
</Tip>

### 实践四：Tool over A2UI（工程侧直出 Envelope，免去渲染子模型推理）

如果你的业务 UI 结构是**完全确定的**（例如固定的订单详情卡、审批回执卡），不想挂载 `A2uiMiddleware` 触发渲染子 Agent 的 LLM 推理，在前端已集成 A2UI 渲染器的基础上，可以直接在普通业务 `@Tool` 中用代码组装并返回标准的 A2UI v1.0 Envelope JSON：

```java
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.extensions.a2ui.catalog.A2uiCatalog;
import io.agentscope.extensions.a2ui.envelope.A2uiEnvelope;
import io.agentscope.extensions.a2ui.envelope.A2uiEnvelopeUtils;
import java.util.List;
import java.util.Map;

public class OrderTools {

    @Tool(name = "show_order_card", description = "Query order and return an A2UI card directly")
    public String showOrderCard(@ToolParam(name = "orderId") String orderId) {
        List<Map<String, Object>> components = List.of(
                Map.of("id", "root", "component", "Card", "child", "col"),
                Map.of("id", "col", "component", "Column", "children", List.of("title", "status")),
                Map.of("id", "title", "component", "Text", "text", "订单 " + orderId, "variant", "h3"),
                Map.of("id", "status", "component", "Text", "text", Map.of("@path", "/status")));

        A2uiEnvelope envelope = A2uiEnvelope.createSurface(
                "order-" + orderId,
                A2uiCatalog.BASIC_CATALOG_ID,
                components,
                Map.of("status", "已发货"));

        return A2uiEnvelopeUtils.toJson(envelope);
    }
}
```

- **零额外模型开销**：无需启动渲染子 Agent，省去额外的 LLM 推理耗时与 Token 消耗。
- **100% 确定性输出**：组件结构、文案与数据绑定完全由 Java 代码控制，前端收到工具结果后照常识别 `messages` 并交给 `@a2ui/react` 等渲染器直接绘制。
