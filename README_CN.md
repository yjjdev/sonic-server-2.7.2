<p align="center">
  <img width="80px" src="https://raw.githubusercontent.com/SonicCloudOrg/sonic-server/main/logo.png">
</p>
<p align="center">🎉Sonic云真机平台</p>
<p align="center">
  <a href="https://github.com/SonicCloudOrg/sonic-server/blob/main/README.md">  
    English
  </a>
  <span>| 简体中文</span>
</p>
<p align="center">
  <a href='https://gitee.com/sonic-cloud/sonic-server/stargazers'><img src='https://gitee.com/sonic-cloud/sonic-server/badge/star.svg?theme=gvp' alt='star'></img></a>
  <a href="#">  
    <img src="https://img.shields.io/github/v/release/SonicCloudOrg/sonic-server?include_prereleases">
  </a>
  <a href="#">  
    <img src="https://img.shields.io/github/commit-activity/m/SonicCloudOrg/sonic-agent">
  </a>
  <a href="https://github.com/SonicCloudOrg/sonic-server/blob/main/LICENSE">  
    <img src="https://img.shields.io/github/license/SonicCloudOrg/sonic-server?color=green&label=license&logo=license&logoColor=green">
  </a>
</p>

### 官方网站

[Sonic Official Website](https://soniccloudorg.github.io/)

## 背景

#### 什么是 Sonic ?

> Sonic是一个集移动设备远程控制调试与自动化测试的平台，用心为全球开发者以及测试工程师打造更好的使用体验。
>
>  如果你想参与其中，欢迎加入！💪
>
> 如果你想支持，可以给我一个star。⭐

## 部署 & 文档

看 [这里](https://soniccloudorg.github.io/deploy/back-end-deploy.html)

## 打包

```
mvn package
```

## 赞助商

感谢所有赞助商！

[<img src="https://ceshiren.com/uploads/default/original/3X/7/0/70299922296e93e2dcab223153a928c4bfb27df9.jpeg" alt="霍格沃兹测试开发学社" width="500">](https://qrcode.testing-studio.com/f?from=sonic&url=https://ceshiren.com)

> [霍格沃兹测试开发学社](https://qrcode.testing-studio.com/f?from=sonic&url=https://ceshiren.com)
>
是业界领先的测试开发技术高端教育品牌，隶属于[测吧（北京）科技有限公司](http://qrcode.testing-studio.com/f?from=sonic&url=https://www.testing-studio.com)
> 。学院课程由一线大厂测试经理与资深测试开发专家参与研发，实战驱动。课程涵盖 web/app
>
自动化测试、接口测试、性能测试、安全测试、持续集成/持续交付/DevOps，测试左移&右移、精准测试、测试平台开发、测试管理等内容，帮助测试工程师实现测试开发技术转型。通过优秀的学社制度（奖学金、内推返学费、行业竞赛等多种方式）来实现学员、学社及用人企业的三方共赢。[进入测试开发技术能力测评!](https://qrcode.testing-studio.com/f?from=sonic&url=https://ceshiren.com/t/topic/14940)

## 开源许可协议

[License](LICENSE)

## 飞书登录

控制端从本地的 `.env.feishu` 读取 `FEISHU_APP_ID`、`FEISHU_APP_SECRET` 和 `FEISHU_REDIRECT_URI`。请在飞书开放平台应用的「安全设置」中登记完全一致的重定向 URL。本机 Docker 环境使用 `http://localhost:3000/Login`，部署到其他地址时请同步更新该配置。

本地 Docker 部署可在原有 Compose 参数中加入 `-f docker-compose.feishu.yml` 以挂载新构建的控制端 JAR。先使用 JDK 17 和 Maven 执行 `mvn -pl sonic-server-controller -am package -DskipTests`，再在 `sonic-client-web` 中执行 `npm ci --legacy-peer-deps` 和 `npm run build`。前端通过 `docker-compose.local.yml` 挂载构建产物。重建控制端容器后即可加载飞书配置。

首次授权会创建独立的 Sonic 用户，后续授权通过飞书返回的 Open ID 找到该用户。现有账号仍通过原入口登录。

如果新版 Node.js 报错 `__dirname is not defined in ES module scope`，可在前端目录用 `node --no-experimental-require-module node_modules/vite/bin/vite.js build` 构建。
