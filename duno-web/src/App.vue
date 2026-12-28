<script setup lang="ts">
import { ref } from 'vue'

const activeSection = ref('overview')
const sections = [
  { id: 'overview', label: '总览', icon: '◫' },
  { id: 'identity', label: '身份与组织', icon: '◎' },
  { id: 'security', label: '安全策略', icon: '◇' },
  { id: 'audit', label: '审计中心', icon: '≋' },
]

const title = () => sections.find((item) => item.id === activeSection.value)?.label ?? '总览'
</script>

<template>
  <div class="shell">
    <aside class="sidebar">
      <a class="brand" href="#" aria-label="Duno 首页">
        <span class="brand-mark">盾</span>
        <span><strong>Duno</strong><small>盾诺 · 安全应用基座</small></span>
      </a>

      <div class="nav-caption">工作空间</div>
      <nav aria-label="主导航">
        <button
          v-for="item in sections"
          :key="item.id"
          class="nav-item"
          :class="{ active: activeSection === item.id }"
          type="button"
          @click="activeSection = item.id"
        >
          <span class="nav-icon">{{ item.icon }}</span>
          {{ item.label }}
        </button>
      </nav>

      <div class="sidebar-bottom">
        <span class="status-dot"></span>
        <span>界面原型 · 尚未连接业务服务</span>
      </div>
    </aside>

    <main class="main">
      <header class="topbar">
        <div class="breadcrumb">Duno <span>/</span> {{ title() }}</div>
        <div class="profile"><span class="avatar">D</span><span>演示界面</span></div>
      </header>

      <section class="content">
        <div class="eyebrow">SECURE APPLICATION FOUNDATION</div>
        <h1>{{ title() }}</h1>
        <p class="lead">让安全能力成为默认能力，让复杂管理保持清晰简单。</p>

        <template v-if="activeSection === 'overview'">
          <div class="welcome-card">
            <div>
              <div class="welcome-label">欢迎使用 Duno 盾诺</div>
              <h2>安全、清晰、可验证。</h2>
              <p>这里将成为企业安全管理的统一入口。当前版本正在搭建基础工程，身份、组织与权限管理的服务端接口已逐步建立，前端工作台正在接入中。</p>
            </div>
            <div class="shield-art" aria-hidden="true"><span>盾</span></div>
          </div>

          <div class="section-heading">
            <div><h2>建设进度</h2><p>当前工程阶段的真实交付状态</p></div>
            <span class="phase">BOOTSTRAP · 0.1.0</span>
          </div>

          <div class="progress-grid">
            <article class="progress-card">
              <span class="card-icon">⌘</span>
              <strong>工程基座</strong>
              <span class="card-state done">已建立</span>
              <p>Maven 多模块与 Spring Boot 服务入口</p>
            </article>
            <article class="progress-card">
              <span class="card-icon">▤</span>
              <strong>数据底座</strong>
              <span class="card-state working">初始化中</span>
              <p>PostgreSQL 与 Flyway 数据库迁移</p>
            </article>
            <article class="progress-card">
              <span class="card-icon">♙</span>
              <strong>身份与组织 API</strong>
              <span class="card-state working">服务端已交付</span>
              <p>用户、角色、部门、岗位查询与管理接口；前端尚未接入</p>
            </article>
            <article class="progress-card">
              <span class="card-icon">≋</span>
              <strong>审计与核验</strong>
              <span class="card-state planned">建设中</span>
              <p>审计事件查询已具备基础接口，防篡改链与独立核验待完善</p>
            </article>
          </div>
        </template>

        <div v-else class="placeholder-card">
          <span class="placeholder-icon">◇</span>
          <h2>{{ title() }}模块正在建设</h2>
          <p>此入口目前仅用于导航结构预览，尚未接入真实业务功能。</p>
          <button type="button" class="back-button" @click="activeSection = 'overview'">返回总览</button>
        </div>
      </section>
    </main>
  </div>
</template>
