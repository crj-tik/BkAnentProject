# Contract 集成 Provider 规范

> 历史方案。独立合同业务域和 `contract-service` 已退役；本文件中的合同 OCR/电子签步骤不用于当前部署。媒体 Worker 的图像生成说明仍可参考其对应章节，当前服务边界见[当前架构](current-architecture.md)。

## 1. 目的

本文档定义 `contract-service` 当前使用的 OCR 与电子签 provider 名称规范。

统一常量定义位置：

- [ContractProviderNames.java](/D:/project/BkAnentProject/BkAnentProject/contract-service/src/main/java/com/bkanent/contract/config/ContractProviderNames.java:1)

## 2. OCR Provider

规范名称：

- `mock-ocr-provider`
- `vendor-ocr-provider`

兼容别名：

- `mock`
- `vendor`
- `third-party-ocr`
- `dashscope`

当前行为：

- `mock-ocr-provider`
  - 返回确定性的模拟 OCR 结果
  - 适合本地开发与联调测试
- `vendor-ocr-provider`
  - 通用第三方 OCR 占位实现
  - 用于替代旧的 `dashscope` 命名占位方案

## 3. 电子签 Provider

规范名称：

- `mock-esign-provider`
- `esign-cn`
- `fadada`

兼容别名：

- `mock`
- `esign_cn`

当前行为：

- `mock-esign-provider`
  - 返回模拟签章结果
- `esign-cn`
  - E-Sign CN 占位实现
- `fadada`
  - 法大大占位实现

## 4. 配置位置

Nacos 配置文件：

- [contract-service.yaml](/D:/project/BkAnentProject/BkAnentProject/nacos/contract-service.yaml:1)

关键配置项均在 Nacos 中直接维护字面值，不在 `.env` 重复定义：

- `contract.integration.mode`
- `contract.integration.ocr-provider`
- `contract.integration.esign-provider`

Docker 开发默认值（仅显式 `local` 允许模拟）：

```yaml
contract:
  integration:
    mode: local
    ocr-provider: mock-ocr-provider
    esign-provider: mock-esign-provider
```

分布式生产部署必须在 Nacos 显式设 `contract.integration.mode: real`，并同时选择已接入的真实 OCR 和电子签 provider。`vendor-ocr-provider` 已被 KE 网关百度通用文字识别替代（provider 名 `baidu-general`，`KeBaiduContractOcrExtractor`：服务端下载附件→base64→`POST {KE_OCR_BASE_URL}/ocr/general`，实测中文合同文本 5/5 行识别正确、延迟 0.4–0.8s；百度后端无法拉取内网 URL，因此不走 image_url）。电子签 `esign-cn`、`fadada` 仍是占位实现，选择其名称或仅改为 `real` 不代表真实集成已就绪；未实现应明确失败，不能回退模拟成功。第三方密钥仍由环境变量或密钥管理系统提供，不得写入 Nacos YAML。

媒体服务独立配置生图。开发环境默认 `media.integration.mode=local`，只生成模拟图。切换到 `real` 后，`SiliconFlowImageGenerationClient` 用独立注入的 `SYSTEM_IMAGE_API_KEY` 调用[硅基流动生图接口](https://api-docs.siliconflow.cn/docs/api/images-generations-post)（`POST https://api.siliconflow.cn/v1/images/generations`）。默认模型为 `Kwai-Kolors/Kolors`，每个视角请求一张 `1024x1024` 图片。客户端从 `images[0].url` 下载图片，校验并统一为 PNG 后交给存储流程。

合同技能目录/监听开关以及 `contract.agent` 的模型、温度、token 上限、LLM 风险审查开关也在 Nacos 中直接维护，默认分别为 `deepseek-chat`、`0.2`、`2000`、`true`；依赖 readiness 不因配置收口而降低。

## 5. 演进规则

后续若替换为真实第三方接入，建议遵守以下规则：

1. 尽量保持规范名称稳定，不随实现类名频繁变化。
2. 只有在历史兼容需要时才增加 alias。
3. 通用占位实现不要再绑定具体厂商名。
4. 修改 provider 规范时，同时更新：
   - `ContractProviderNames`
   - 本文档
   - `nacos/contract-service.yaml`
