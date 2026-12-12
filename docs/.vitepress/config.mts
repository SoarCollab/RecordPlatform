import { defineConfig } from "vitepress";
import { withMermaid } from "vitepress-plugin-mermaid";

export default withMermaid(
  defineConfig({
    base: '/RecordPlatform/',

    // Vite build configuration
    vite: {
      build: {
        // Mermaid and other diagram libraries are large but necessary
        // Increase warning limit to suppress false positives
        chunkSizeWarningLimit: 2000,
      },
    },
    title: "RecordPlatform",
    description:
      "Enterprise-grade file attestation platform powered by blockchain and distributed storage",

    head: [["link", { rel: "icon", href: "/favicon.ico" }]],

    // Ignore localhost links (development environment URLs)
    ignoreDeadLinks: [/^http:\/\/localhost/],

    // Exclude implementation plan files from VitePress processing
    srcExclude: ["**/superpowers/**"],

    locales: {
      en: {
        label: "English",
        lang: "en",
        link: "/en/",
        themeConfig: {
          nav: [
            { text: "Guide", link: "/en/getting-started/", activeMatch: "/en/getting-started/" },
            { text: "Architecture", link: "/en/architecture/", activeMatch: "/en/architecture/" },
            { text: "Deployment", link: "/en/deployment/", activeMatch: "/en/deployment/" },
            { text: "API", link: "/en/api/", activeMatch: "/en/api/" },
            { text: "Development", link: "/en/development/", activeMatch: "/en/development/" },
            { text: "Performance", link: "/en/perf/k6-loadtest", activeMatch: "/en/perf/" },
            { text: "Troubleshooting", link: "/en/troubleshooting/", activeMatch: "/en/troubleshooting/" },
          ],
          sidebar: {
            "/en/getting-started/": [
              {
                text: "Getting Started",
                collapsed: false,
                items: [
                  { text: "Overview", link: "/en/getting-started/" },
                  {
                    text: "Prerequisites",
                    link: "/en/getting-started/prerequisites",
                  },
                  {
                    text: "Installation",
                    link: "/en/getting-started/installation",
                  },
                  {
                    text: "Configuration",
                    link: "/en/getting-started/configuration",
                  },
                  {
                    text: "Frontend",
                    link: "/en/getting-started/frontend",
                  },
                  {
                    text: "Public Verifier",
                    link: "/en/getting-started/public-verifier",
                  },
                ],
              },
            ],
            "/en/architecture/": [
              {
                text: "Architecture",
                collapsed: false,
                items: [
                  { text: "Overview", link: "/en/architecture/" },
                  {
                    text: "System Overview",
                    link: "/en/architecture/system-overview",
                  },
                  {
                    text: "Delivery Evidence",
                    link: "/en/architecture/delivery-evidence",
                  },
                  {
                    text: "Distributed Storage",
                    link: "/en/architecture/distributed-storage",
                  },
                  {
                    text: "Chunk Manifest",
                    link: "/en/architecture/chunk-manifest",
                  },
                  {
                    text: "Blockchain Integration",
                    link: "/en/architecture/blockchain-integration",
                  },
                  { text: "Security", link: "/en/architecture/security" },
                  { text: "File Version Chain", link: "/en/architecture/file-version-chain" },
                  { text: "Legacy Sunset Plan", link: "/en/architecture/legacy-sunset-plan" },
                ],
              },
            ],
            "/en/development/": [
              {
                text: "Development",
                collapsed: false,
                items: [
                  { text: "Overview", link: "/en/development/" },
                  { text: "Local Dev Setup", link: "/en/development/local-dev" },
                  { text: "Contributing", link: "/en/development/contributing" },
                  { text: "Testing", link: "/en/development/testing" },
                ],
              },
            ],
            "/en/deployment/": [
              {
                text: "Deployment",
                collapsed: false,
                items: [
                  { text: "Overview", link: "/en/deployment/" },
                  {
                    text: "Environment Setup",
                    link: "/en/deployment/environment-setup",
                  },
                  {
                    text: "Docker Compose",
                    link: "/en/deployment/docker-compose",
                  },
                  { text: "Production", link: "/en/deployment/production" },
                  { text: "Kubernetes (Helm)", link: "/en/deployment/kubernetes" },
                  { text: "Monitoring", link: "/en/deployment/monitoring" },
                  { text: "Platform Control Plane", link: "/en/deployment/platform-control-plane" },
                ],
              },
            ],
            "/en/api/": [
              {
                text: "API Reference",
                collapsed: false,
                items: [
                  { text: "Overview", link: "/en/api/" },
                  { text: "Error Codes", link: "/en/api/error-codes" },
                ],
              },
            ],
            "/en/troubleshooting/": [
              {
                text: "Troubleshooting",
                collapsed: false,
                items: [
                  { text: "Overview", link: "/en/troubleshooting/" },
                  {
                    text: "Common Issues",
                    link: "/en/troubleshooting/common-issues",
                  },
                ],
              },
            ],
            "/en/perf/": [
              {
                text: "Performance",
                collapsed: false,
                items: [
                  {
                    text: "k6 Load Testing",
                    link: "/en/perf/k6-loadtest",
                  },
                ],
              },
            ],
          },
        },
      },
      zh: {
        label: "中文",
        lang: "zh-CN",
        link: "/zh/",
        themeConfig: {
          nav: [
            { text: "指南", link: "/zh/getting-started/", activeMatch: "/zh/getting-started/" },
            { text: "架构", link: "/zh/architecture/", activeMatch: "/zh/architecture/" },
            { text: "部署", link: "/zh/deployment/", activeMatch: "/zh/deployment/" },
            { text: "API", link: "/zh/api/", activeMatch: "/zh/api/" },
            { text: "开发指南", link: "/zh/development/", activeMatch: "/zh/development/" },
            { text: "性能测试", link: "/zh/perf/k6-loadtest", activeMatch: "/zh/perf/" },
            { text: "故障排查", link: "/zh/troubleshooting/", activeMatch: "/zh/troubleshooting/" },
          ],
          sidebar: {
            "/zh/getting-started/": [
              {
                text: "快速开始",
                collapsed: false,
                items: [
                  { text: "概述", link: "/zh/getting-started/" },
                  {
                    text: "环境准备",
                    link: "/zh/getting-started/prerequisites",
                  },
                  {
                    text: "安装部署",
                    link: "/zh/getting-started/installation",
                  },
                  {
                    text: "配置说明",
                    link: "/zh/getting-started/configuration",
                  },
                  {
                    text: "前端开发",
                    link: "/zh/getting-started/frontend",
                  },
                  {
                    text: "公开验证器",
                    link: "/zh/getting-started/public-verifier",
                  },
                ],
              },
            ],
            "/zh/architecture/": [
              {
                text: "系统架构",
                collapsed: false,
                items: [
                  { text: "概述", link: "/zh/architecture/" },
                  {
                    text: "系统总览",
                    link: "/zh/architecture/system-overview",
                  },
                  {
                    text: "交付证据矩阵",
                    link: "/zh/architecture/delivery-evidence",
                  },
                  {
                    text: "分布式存储",
                    link: "/zh/architecture/distributed-storage",
                  },
                  {
                    text: "分片 Manifest",
                    link: "/zh/architecture/chunk-manifest",
                  },
                  {
                    text: "区块链集成",
                    link: "/zh/architecture/blockchain-integration",
                  },
                  { text: "安全设计", link: "/zh/architecture/security" },
                  { text: "文件版本链", link: "/zh/architecture/file-version-chain" },
                  { text: "代码演进指南", link: "/zh/architecture/code-evolution" },
                  { text: "兼容路径日落计划", link: "/zh/architecture/legacy-sunset-plan" },
                ],
              },
            ],
            "/zh/development/": [
              {
                text: "开发指南",
                collapsed: false,
                items: [
                  { text: "概述", link: "/zh/development/" },
                  { text: "本地开发环境", link: "/zh/development/local-dev" },
                  { text: "贡献指南", link: "/zh/development/contributing" },
                  { text: "测试策略", link: "/zh/development/testing" },
                ],
              },
            ],
            "/zh/deployment/": [
              {
                text: "部署指南",
                collapsed: false,
                items: [
                  { text: "概述", link: "/zh/deployment/" },
                  {
                    text: "环境搭建",
                    link: "/zh/deployment/environment-setup",
                  },
                  {
                    text: "Docker Compose",
                    link: "/zh/deployment/docker-compose",
                  },
                  { text: "生产环境", link: "/zh/deployment/production" },
                  { text: "Kubernetes (Helm)", link: "/zh/deployment/kubernetes" },
                  { text: "监控配置", link: "/zh/deployment/monitoring" },
                  { text: "平台控制面", link: "/zh/deployment/platform-control-plane" },
                ],
              },
            ],
            "/zh/api/": [
              {
                text: "API 参考",
                collapsed: false,
                items: [
                  { text: "概述", link: "/zh/api/" },
                  { text: "错误码参考", link: "/zh/api/error-codes" },
                ],
              },
            ],
            "/zh/troubleshooting/": [
              {
                text: "故障排除",
                collapsed: false,
                items: [
                  { text: "概述", link: "/zh/troubleshooting/" },
                  {
                    text: "常见问题",
                    link: "/zh/troubleshooting/common-issues",
                  },
                ],
              },
            ],
            "/zh/perf/": [
              {
                text: "性能测试",
                collapsed: false,
                items: [
                  {
                    text: "k6 压测",
                    link: "/zh/perf/k6-loadtest",
                  },
                ],
              },
            ],
          },
        },
      },
    },

    themeConfig: {
      logo: "/logo.svg",
      socialLinks: [
        {
          icon: "github",
          link: "https://github.com/SoarCollab/RecordPlatform",
        },
      ],
      search: {
        provider: "local",
      },
      footer: {
        message: "Released under the Apache 2.0 License.",
        copyright: "Copyright © 2025-2026 RecordPlatform",
      },
    },

    // Mermaid configuration - 使用 default 主题以支持自动深色模式切换
    mermaid: {
      // 使用 default 主题允许插件自动在明暗模式间切换
      // 'base' 主题会锁定颜色，不会响应主题变化
      flowchart: {
        curve: "basis",
        padding: 20,
        nodeSpacing: 50,
        rankSpacing: 60,
        htmlLabels: true,
        useMaxWidth: true,
      },
      sequence: {
        mirrorActors: false,
        bottomMarginAdj: 10,
        actorFontSize: 14,
        noteFontSize: 13,
        messageFontSize: 14,
        useMaxWidth: true,
      },
    },
    mermaidPlugin: {
      class: "mermaid",
    },
  })
);
