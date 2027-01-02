<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'

type User = {
  id: number
  username: string
  displayName: string
  status: string
  departmentId: number | null
  departmentName: string | null
  lastLoginAt: string | null
  roleCodes: string[]
  positionCodes: string[]
}
type UserPage = { items: User[]; total: number; page: number; size: number }
type ApiEnvelope<T> = { success: boolean; code: string; message: string; data: T; traceId: string }

const setupTokenFromUrl = ref(new URLSearchParams(window.location.hash.replace(/^#/, '')).get('setup') ?? '')
const activationPassword = ref('')
const activationConfirm = ref('')
const activationLoading = ref(false)
const activationError = ref('')
const activationMessage = ref('')
const authStatus = ref<'checking' | 'authenticated' | 'anonymous'>('checking')
const loginStage = ref<'credentials' | 'mfa'>('credentials')
const loginUsername = ref('')
const loginPassword = ref('')
const loginCode = ref('')
const loginLoading = ref(false)
const loginError = ref('')
const loginMessage = ref('')
const activeSection = ref('overview')
type NavigationItem = { id: string; label: string; icon: string; pageKey: string; componentKey: string; modelId: number | null; routePath: string; parentId: number | null; sortOrder: number }
const sections = ref<NavigationItem[]>([{ id: 'overview', label: '总览', icon: '◫', pageKey: 'overview', componentKey: 'overview', modelId: null, routePath: '/app/overview', parentId: null, sortOrder: 10 }])
const navigationPermissions = ref<string[]>([])
const navigationLoading = ref(false)
const hasPermission = (code: string) => navigationPermissions.value.includes(code)
const canReadUsers = computed(() => hasPermission('identity.user.read') || canManageUsers.value)
const canManageUsers = computed(() => hasPermission('identity.user.manage'))
const canUnlockUsers = computed(() => hasPermission('identity.user.unlock'))
const canReadDepartments = computed(() => hasPermission('identity.department.read') || hasPermission('identity.department.manage'))
const canManageDepartments = computed(() => hasPermission('identity.department.manage'))
const canReadPositions = computed(() => hasPermission('identity.position.read') || hasPermission('identity.position.manage'))
const canManagePositions = computed(() => hasPermission('identity.position.manage'))
const canReadRoles = computed(() => hasPermission('security.role.read'))
const canManageRoles = computed(() => hasPermission('security.role.manage'))
const canReadMenus = computed(() => navigationPermissions.value.includes('security.menu.read'))
const canManageMenus = computed(() => navigationPermissions.value.includes('security.menu.manage'))
const title = computed(() => sections.value.find((item) => item.id === activeSection.value)?.label ?? '总览')
const activeComponent = computed(() => sections.value.find((item) => item.id === activeSection.value)?.componentKey ?? 'overview')
const activeModelNavigationItem = computed(() => sections.value.find((item) => item.id === activeSection.value && item.componentKey === 'model-records') ?? null)
function refreshActiveModelPage() { if (activeModelNavigationItem.value) void openRegisteredModelPage(activeModelNavigationItem.value) }
function navigateToComponent(componentKey: string) {
  const destination = sections.value.find((item) => item.componentKey === componentKey)
  if (destination) navigateToMenu(destination)
}
function navigateToMenu(item: NavigationItem) {
  activeSection.value = item.id
  if (item.componentKey === 'model-records' && item.modelId !== null) void openRegisteredModelPage(item)
  else { runtimeRecordRelease.value = null; runtimeRecordPage.value = null; runtimeRecordEditorOpen.value = false }
  if (item.routePath && window.location.pathname !== item.routePath) {
    window.history.pushState({}, '', item.routePath)
  }
}
function syncRouteFromLocation() {
  const destination = sections.value.find((item) => item.routePath === window.location.pathname)
  if (destination && destination.id !== activeSection.value) {
    activeSection.value = destination.id
    if (destination.componentKey === 'model-records' && destination.modelId !== null) void openRegisteredModelPage(destination)
  }
  else if (!sections.value.some((item) => item.id === activeSection.value)) {
    activeSection.value = sections.value[0]?.id ?? 'overview'
  }
}
function handleLocationChange() { syncRouteFromLocation() }
const keyword = ref('')
const status = ref('')
const page = ref(0)
const pageSize = 10
const users = ref<User[]>([])
const total = ref(0)
const loading = ref(false)
const loaded = ref(false)
const error = ref('')
const traceId = ref('')
const selectedUser = ref<User | null>(null)
const detailLoading = ref(false)
const mutationLoading = ref(false)
const setupTokenLoading = ref(false)
const loginUnlockLoading = ref(false)
const detailError = ref('')
const actionMessage = ref('')
const pageCount = computed(() => Math.max(1, Math.ceil(total.value / pageSize)))
const createUserOpen = ref(false)
const createUserLoading = ref(false)
const createUserError = ref('')
const newUsername = ref('')
const newDisplayName = ref('')
const setupLink = ref('')
const setupTokenCopied = ref(false)
const newDepartmentId = ref('')
const profileName = ref('')
const profileSaving = ref(false)


type Department = { id: number; parentId: number | null; parentName: string | null; departmentCode: string; departmentName: string; sortOrder: number; status: string; userCount: number }
type Position = { id: number; departmentId: number; departmentName: string; positionCode: string; positionName: string; sortOrder: number; status: string; userCount: number }
const identityTab = ref<'users' | 'departments' | 'positions'>('users')
const departments = ref<Department[]>([])
const positions = ref<Position[]>([])
const organizationLoading = ref(false)
const organizationError = ref('')
const organizationMessage = ref('')
const organizationLoaded = ref(false)

async function activateAccount() {
  activationError.value = ''
  activationMessage.value = ''
  if (activationPassword.value.length < 12 || activationPassword.value.length > 128) {
    activationError.value = '密码长度必须为12到128位。'
    return
  }
  if (activationPassword.value !== activationConfirm.value) {
    activationError.value = '两次输入的密码不一致。'
    return
  }
  activationLoading.value = true
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/identity/users/activate', {
      method: 'POST', credentials: 'same-origin', headers,
      body: JSON.stringify({ token: setupTokenFromUrl.value, newPassword: activationPassword.value }),
    })
    const body = await response.json() as ApiEnvelope<null>
    if (!response.ok || !body.success) throw new Error(body.message || '初始化链接无效或已过期。')
    activationMessage.value = '密码设置成功，账号已启用。现在可以返回登录页面使用新密码登录。'
    setupTokenFromUrl.value = ''
    window.history.replaceState({}, document.title, window.location.pathname)
  } catch (cause) {
    activationError.value = cause instanceof Error ? cause.message : '账号初始化失败，请稍后重试。'
  } finally {
    activationLoading.value = false
  }
}

async function loadNavigation() {
  if (navigationLoading.value) return
  navigationLoading.value = true
  try {
    const response = await fetch('/api/v1/system/navigation', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<{ sections: NavigationItem[]; grantedPermissionCodes: string[] }>
    if (!response.ok || !body.success) throw new Error(body.message || '工作台导航读取失败。')
    sections.value = body.data.sections
    navigationPermissions.value = body.data.grantedPermissionCodes
    if (!canReadUsers.value && identityTab.value === 'users') {
      identityTab.value = canReadDepartments.value ? 'departments' : canReadPositions.value ? 'positions' : 'users'
    }
    if (!sections.value.some((item) => item.id === activeSection.value)) activeSection.value = sections.value[0]?.id ?? 'overview'
    if (!navigationPermissions.value.includes('security.role.read') && securityTab.value === 'roles') {
      securityTab.value = navigationPermissions.value.includes('security.menu.read') ? 'menus' : 'mfa'
    }
    if (!navigationPermissions.value.includes('security.menu.read') && securityTab.value === 'menus') {
      securityTab.value = navigationPermissions.value.includes('security.role.read') ? 'roles' : 'mfa'
    }
    if (navigationPermissions.value.includes('security.menu.read')) {
      await Promise.all([loadMenuCatalog(), loadPageRegistry()])
      syncRouteFromLocation()
    }
  } catch {
    sections.value = [{ id: 'overview', label: '总览', icon: '◫', pageKey: 'overview', componentKey: 'overview', modelId: null, routePath: '/app/overview', parentId: null, sortOrder: 10 }]
    navigationPermissions.value = []
    activeSection.value = 'overview'
  } finally {
    navigationLoading.value = false
  }
}

async function loadMenuCatalog() {
  if (!canReadMenus.value || menuLoading.value) return
  menuLoading.value = true
  menuError.value = ''
  try {
    const response = await fetch('/api/v1/system/menus', { credentials: 'same-origin', headers: { Accept: 'application/json' } })
    const body = await response.json() as ApiEnvelope<MenuRecord[]>
    if (!response.ok || !body.success) throw new Error(body.message || '菜单目录读取失败。')
    menuRecords.value = body.data
  } catch (cause) {
    menuError.value = cause instanceof Error ? cause.message : '菜单目录读取失败。'
  } finally {
    menuLoading.value = false
  }
}
async function loadPageRegistry() {
  if (!canReadMenus.value || pageRegistryLoading.value) return
  pageRegistryLoading.value = true
  pageRegistryError.value = ''
  try {
    const response = await fetch('/api/v1/system/pages', { credentials: 'same-origin', headers: { Accept: 'application/json' } })
    const body = await response.json() as ApiEnvelope<PageRegistryRecord[]>
    if (!response.ok || !body.success) throw new Error(body.message || '页面注册表读取失败。')
    pageRegistry.value = body.data
  } catch (cause) {
    pageRegistryError.value = cause instanceof Error ? cause.message : '页面注册表读取失败。'
  } finally {
    pageRegistryLoading.value = false
  }
}
async function savePageRegistry(url: string, method: string, payload: unknown, success: string) {
  pageRegistryError.value = ''
  pageRegistryMessage.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch(url, { method, credentials: 'same-origin', headers, body: JSON.stringify(payload) })
    const body = await response.json() as ApiEnvelope<PageRegistryRecord>
    if (!response.ok || !body.success) throw new Error(body.message || '页面注册操作失败。')
    pageRegistryMessage.value = success
    await loadPageRegistry()
    await loadNavigation()
  } catch (cause) {
    pageRegistryError.value = cause instanceof Error ? cause.message : '页面注册操作失败。'
  }
}
async function createPageRegistration() {
  if (!canManageMenus.value) return
  const pageKey = window.prompt('页面标识（小写字母开头，仅允许字母、数字、下划线和短横线）')?.trim()
  if (!pageKey) return
  const routePath = window.prompt('站内路由路径（必须以 /app/ 开头）', `/app/${pageKey}`)?.trim()
  if (!routePath) return
  const componentKey = window.prompt('选择已打包页面组件：overview / identity / security / developer / backups / audit / model-records', 'developer')?.trim()
  if (!componentKey) return
  let modelId: number | null = null
  if (componentKey === 'model-records') {
    const rawModelId = window.prompt('输入已发布数据模型 ID（必须至少发布过一个版本）')?.trim()
    if (!rawModelId) return
    modelId = Number(rawModelId)
    if (!Number.isSafeInteger(modelId) || modelId < 1) { pageRegistryError.value = '模型 ID 必须是正整数。'; return }
  }
  const label = window.prompt('页面名称')?.trim()
  if (!label) return
  await savePageRegistry('/api/v1/system/pages', 'POST', { pageKey, routePath, componentKey, modelId, label }, '页面注册已创建。')
}
async function editPageRegistration(page: PageRegistryRecord) {
  if (!canManageMenus.value) return
  const routePath = window.prompt('站内路由路径', page.routePath)?.trim()
  if (!routePath) return
  const label = window.prompt('页面名称', page.label)?.trim()
  if (!label || (routePath === page.routePath && label === page.label)) return
  await savePageRegistry(`/api/v1/system/pages/${encodeURIComponent(page.pageKey)}`, 'PUT',
    { expectedVersion: page.version, routePath, label }, '页面注册已更新。')
}
async function togglePageRegistration(page: PageRegistryRecord) {
  if (!canManageMenus.value) return
  const status = page.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE'
  await savePageRegistry(`/api/v1/system/pages/${encodeURIComponent(page.pageKey)}/status`, 'PATCH',
    { expectedVersion: page.version, status }, status === 'ACTIVE' ? '页面注册已启用。' : '页面注册已停用。')
}
async function createMenuItem() {
  if (!canManageMenus.value) return
  const code = window.prompt('菜单编码（例如 reports）')?.trim()
  if (!code) return
  const label = window.prompt('菜单名称')?.trim()
  if (!label) return
  if (!availableMenuPageKeys.value.length) {
    menuError.value = '当前没有可分配的页面注册项。请先在“页面注册”中登记新的页面标识，再回来添加菜单。'
    return
  }
  const pageKey = window.prompt(`选择未占用页面标识：${availableMenuPageKeys.value.join(' / ')}`)?.trim()
  if (!pageKey) return
  const parentCode = window.prompt('父级菜单编码（留空表示顶级菜单）')?.trim() || null
  const requirementsInput = window.prompt('所需权限编码，多个用逗号分隔；留空表示所有已登录用户可见')
  if (requirementsInput === null) return
  const requiredPermissionCodes = requirementsInput.split(',').map((code) => code.trim()).filter(Boolean)
  const matchModeInput = requiredPermissionCodes.length
    ? window.prompt('权限匹配模式：ANY=满足任意一项，ALL=必须全部满足', 'ANY')
    : 'ANY'
  if (matchModeInput === null) return
  const permissionMatchMode = matchModeInput.trim().toUpperCase() || 'ANY'
  if (!['ANY', 'ALL'].includes(permissionMatchMode) || requiredPermissionCodes.length > 20) {
    menuError.value = '权限匹配模式无效，或权限数量超过20项。'
    return
  }
  const sortOrder = Number(window.prompt('排序值（0–100000）', '100') ?? '100')
  if (!Number.isInteger(sortOrder) || sortOrder < 0 || sortOrder > 100000) {
    menuError.value = '排序值必须是 0 到 100000 的整数。'
    return
  }
  await saveMenuItem('/api/v1/system/menus', 'POST', {
    code, parentCode, label, icon: '▦', pageKey,
    requiredPermissionCode: requiredPermissionCodes[0] ?? null,
    requiredPermissionCodes, permissionMatchMode, sortOrder,
  })
}
async function editMenuItem(item: MenuRecord) {
  if (!canManageMenus.value) return
  const label = window.prompt('修改菜单名称', item.label)?.trim()
  if (!label) return
  const currentParent = item.parentId ? menuRecords.value.find((candidate) => candidate.id === item.parentId)?.code ?? '' : ''
  const parentCode = window.prompt('父级菜单编码（留空表示顶级菜单）', currentParent)?.trim() || null
  const requirementsInput = window.prompt('所需权限编码，多个用逗号分隔；留空表示所有已登录用户可见', item.requiredPermissionCodes.join(', '))
  if (requirementsInput === null) return
  const requiredPermissionCodes = requirementsInput.split(',').map((code) => code.trim()).filter(Boolean)
  const matchModeInput = requiredPermissionCodes.length
    ? window.prompt('权限匹配模式：ANY=满足任意一项，ALL=必须全部满足', item.permissionMatchMode)
    : 'ANY'
  if (matchModeInput === null) return
  const permissionMatchMode = matchModeInput.trim().toUpperCase() || item.permissionMatchMode
  if (!['ANY', 'ALL'].includes(permissionMatchMode) || requiredPermissionCodes.length > 20) {
    menuError.value = '权限匹配模式无效，或权限数量超过20项。'
    return
  }
  const sortOrder = Number(window.prompt('排序值（0–100000）', String(item.sortOrder)) ?? String(item.sortOrder))
  if (!Number.isInteger(sortOrder) || sortOrder < 0 || sortOrder > 100000) {
    menuError.value = '排序值必须是 0 到 100000 的整数。'
    return
  }
  if (label === item.label && parentCode === currentParent
      && requiredPermissionCodes.join('|') === item.requiredPermissionCodes.join('|')
      && permissionMatchMode === item.permissionMatchMode && sortOrder === item.sortOrder) return
  await saveMenuItem(`/api/v1/system/menus/${encodeURIComponent(item.code)}`, 'PUT', {
    expectedVersion: item.version, code: item.code, parentCode, label,
    icon: item.icon, pageKey: item.pageKey,
    requiredPermissionCode: requiredPermissionCodes[0] ?? null,
    requiredPermissionCodes, permissionMatchMode, sortOrder,
  })
}
function canMoveMenuItem(item: MenuRecord, direction: 'UP' | 'DOWN') {
  const siblings = menuRecords.value
    .filter((candidate) => candidate.parentId === item.parentId)
    .sort((a, b) => a.sortOrder - b.sortOrder || a.id - b.id)
  const index = siblings.findIndex((candidate) => candidate.id === item.id)
  return direction === 'UP' ? index > 0 : index >= 0 && index < siblings.length - 1
}
async function moveMenuItem(item: MenuRecord, direction: 'UP' | 'DOWN') {
  if (!canManageMenus.value || !canMoveMenuItem(item, direction)) return
  await saveMenuItem(`/api/v1/system/menus/${encodeURIComponent(item.code)}/order`, 'PATCH', {
    expectedVersion: item.version, direction,
  })
}
async function toggleMenuItem(item: MenuRecord) {
  if (!canManageMenus.value) return
  const status = item.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE'
  await saveMenuItem(`/api/v1/system/menus/${encodeURIComponent(item.code)}/status`, 'PATCH', {
    expectedVersion: item.version, status,
  })
}
async function saveMenuItem(url: string, method: string, payload: unknown) {
  menuError.value = ''
  menuMessage.value = ''
  try {
    const response = await fetch(url, {
      method, credentials: 'same-origin',
      headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
      body: JSON.stringify(payload),
    })
    const body = await response.json() as ApiEnvelope<MenuRecord>
    if (!response.ok || !body.success) throw new Error(body.message || '菜单保存失败。')
    menuMessage.value = '菜单配置已保存，导航权限已重新计算。'
    await loadMenuCatalog()
    await loadNavigation()
  } catch (cause) {
    menuError.value = cause instanceof Error ? cause.message : '菜单保存失败。'
  }
}

async function checkSession() {
  if (setupTokenFromUrl.value) return
  try {
    const response = await fetch('/api/v1/security/mfa/session', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    if (!response.ok) throw new Error('尚未登录')
    const body = await response.json() as ApiEnvelope<{ username: string }>
    if (!body.success || !body.data?.username) throw new Error('尚未登录')
    authStatus.value = 'authenticated'
    await loadNavigation()
  } catch {
    authStatus.value = 'anonymous'
  }
}

async function signIn() {
  if (loginLoading.value) return
  loginError.value = ''
  loginMessage.value = ''
  if (!loginUsername.value.trim() || !loginPassword.value) {
    loginError.value = '请输入用户名和密码。'
    return
  }
  loginLoading.value = true
  try {
    // Let Spring Security authenticate ordinary accounts first. MFA accounts remain
    // disabled in the password-only provider and continue to the restricted challenge.
    const formHeaders = await csrfHeaders()
    const form = new URLSearchParams()
    form.set('username', loginUsername.value.trim())
    form.set('password', loginPassword.value)
    const formResponse = await fetch('/login', {
      method: 'POST', credentials: 'same-origin', redirect: 'follow',
      headers: { ...formHeaders, 'Content-Type': 'application/x-www-form-urlencoded' },
      body: form.toString(),
    })
    if (formResponse.redirected && !new URL(formResponse.url).pathname.endsWith('/login')) {
      window.location.reload()
      return
    }

    // Only accounts that failed password-only authentication reach the MFA challenge.
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/security/mfa/login/challenge', {
      method: 'POST', credentials: 'same-origin', headers,
      body: JSON.stringify({ username: loginUsername.value.trim(), password: loginPassword.value }),
    })
    if (response.ok) {
      const body = await response.json() as ApiEnvelope<null>
      if (body.success) {
        loginStage.value = 'mfa'
        loginPassword.value = ''
        loginMessage.value = '密码验证通过。请输入动态验证码，或使用一次性恢复码。'
        return
      }
    }
    throw new Error('用户名或密码错误，或账户暂时不可用。')
  } catch (cause) {
    loginError.value = cause instanceof Error ? cause.message : '登录失败，请稍后重试。'
  } finally {
    loginLoading.value = false
  }
}

async function completeMfaLogin() {
  if (loginLoading.value) return
  loginError.value = ''
  const code = loginCode.value.trim()
  if (!code) {
    loginError.value = '请输入动态验证码或恢复码。'
    return
  }
  loginLoading.value = true
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/security/mfa/login/complete', {
      method: 'POST', credentials: 'same-origin', headers,
      body: JSON.stringify({ code }),
    })
    const body = await response.json() as ApiEnvelope<null>
    if (body.code === 'MFA_CHALLENGE_REQUIRED') {
      loginStage.value = 'credentials'
      loginCode.value = ''
      loginPassword.value = ''
      loginMessage.value = ''
      loginError.value = '二次验证会话已过期，请重新输入密码。'
      return
    }
    if (!response.ok || !body.success) throw new Error(body.message || '验证码无效，请重试。')
    window.location.reload()
  } catch (cause) {
    loginError.value = cause instanceof Error ? cause.message : '二次验证失败，请重试。'
  } finally {
    loginLoading.value = false
  }
}

function restartLogin() {
  loginStage.value = 'credentials'
  loginCode.value = ''
  loginError.value = ''
  loginMessage.value = ''
  window.location.reload()
}

async function csrfHeaders(): Promise<Record<string, string>> {
  const response = await fetch('/api/v1/security/csrf', { credentials: 'same-origin', headers: { Accept: 'application/json' } })
  if (!response.ok) throw new Error('无法取得安全校验令牌，请刷新页面后重试。')
  const token = await response.json() as { headerName: string; token: string }
  return { Accept: 'application/json', 'Content-Type': 'application/json', [token.headerName]: token.token }
}
async function loadOrganization() {
  organizationLoading.value = true
  organizationError.value = ''
  try {
    const [departmentResponse, positionResponse] = await Promise.all([
      fetch('/api/v1/identity/departments', { credentials: 'same-origin', headers: { Accept: 'application/json' } }),
      fetch('/api/v1/identity/positions', { credentials: 'same-origin', headers: { Accept: 'application/json' } }),
    ])
    const departmentBody = await departmentResponse.json() as ApiEnvelope<Department[]>
    const positionBody = await positionResponse.json() as ApiEnvelope<Position[]>
    if (!departmentResponse.ok || !departmentBody.success) throw new Error(departmentBody.message || '部门目录读取失败。')
    if (!positionResponse.ok || !positionBody.success) throw new Error(positionBody.message || '岗位目录读取失败。')
    departments.value = departmentBody.data
    positions.value = positionBody.data
    organizationLoaded.value = true
  } catch (cause) {
    organizationError.value = cause instanceof Error ? cause.message : '组织目录暂时不可用。'
  } finally {
    organizationLoading.value = false
  }
}
async function saveOrganization(url: string, method: 'POST' | 'PUT' | 'DELETE', body?: object) {
  organizationError.value = ''
  organizationMessage.value = ''
  try {
    const headers = method === 'DELETE' ? await csrfHeaders() : await csrfHeaders()
    const response = await fetch(url, { method, credentials: 'same-origin', headers, ...(body ? { body: JSON.stringify(body) } : {}) })
    const result = await response.json() as ApiEnvelope<unknown>
    if (!response.ok || !result.success) throw new Error(result.message || `操作失败（HTTP ${response.status}）`)
    organizationMessage.value = '操作成功，变更已记录安全审计。'
    await loadOrganization()
    await loadUsers()
  } catch (cause) {
    organizationError.value = cause instanceof Error ? cause.message : '操作失败，请稍后重试。'
  }
}
async function createDepartment() {
  const departmentCode = window.prompt('请输入部门编码（建议使用英文和数字）')?.trim()
  if (!departmentCode) return
  const departmentName = window.prompt('请输入部门名称')?.trim()
  if (!departmentName) return
  const parentInput = window.prompt('父部门 ID（顶级部门留空）')?.trim() ?? ''
  const parentId = parentInput ? Number(parentInput) : null
  if (parentId !== null && (!Number.isSafeInteger(parentId) || parentId <= 0)) { organizationError.value = '父部门 ID 必须是正整数。'; return }
  await saveOrganization('/api/v1/identity/departments', 'POST', { departmentCode, departmentName, parentId, sortOrder: 0 })
}
async function editDepartment(department: Department) {
  const departmentName = window.prompt('修改部门名称', department.departmentName)?.trim()
  if (!departmentName || departmentName === department.departmentName) return
  await saveOrganization(`/api/v1/identity/departments/${department.id}`, 'PUT', { departmentName, parentId: department.parentId, sortOrder: department.sortOrder })
}
async function disableDepartment(department: Department) {
  if (!window.confirm(`确定停用部门“${department.departmentName}”吗？有成员或启用子部门时，服务端会拒绝停用。`)) return
  await saveOrganization(`/api/v1/identity/departments/${department.id}`, 'DELETE')
}
async function createPosition() {
  const activeDepartments = departments.value.filter((item) => item.status === 'ACTIVE')
  if (!activeDepartments.length) { organizationError.value = '请先创建或启用一个部门。'; return }
  const departmentChoices = activeDepartments.map((item) => `${item.id}: ${item.departmentName}`).join('；')
  const departmentId = Number(window.prompt(`请输入所属部门 ID：${departmentChoices}`, String(activeDepartments[0].id)))
  if (!Number.isSafeInteger(departmentId) || !activeDepartments.some((item) => item.id === departmentId)) { organizationError.value = '请选择有效的启用部门 ID。'; return }
  const positionCode = window.prompt('请输入岗位编码')?.trim()
  if (!positionCode) return
  const positionName = window.prompt('请输入岗位名称')?.trim()
  if (!positionName) return
  await saveOrganization('/api/v1/identity/positions', 'POST', { positionCode, positionName, departmentId, sortOrder: 0 })
}
async function editPosition(position: Position) {
  const positionName = window.prompt('修改岗位名称', position.positionName)?.trim()
  if (!positionName || positionName === position.positionName) return
  await saveOrganization(`/api/v1/identity/positions/${position.id}`, 'PUT', { positionName, sortOrder: position.sortOrder })
}
async function disablePosition(position: Position) {
  if (!window.confirm(`确定停用岗位“${position.positionName}”吗？仍有人员任职时，服务端会拒绝停用。`)) return
  await saveOrganization(`/api/v1/identity/positions/${position.id}`, 'DELETE')
}


type MfaStatus = { enabled: boolean; confirmed: boolean; pending: boolean; pendingExpiresAt: string | null }
const securityTab = ref<'roles' | 'menus' | 'pages' | 'mfa' | 'sessions'>('roles')
type MenuRecord = { id: number; code: string; parentId: number | null; label: string; icon: string; pageKey: string; componentKey: string; requiredPermissionCode: string | null; requiredPermissionCodes: string[]; permissionMatchMode: 'ANY' | 'ALL'; sortOrder: number; status: 'ACTIVE' | 'DISABLED'; version: number }
type PageRegistryRecord = { pageKey: string; routePath: string; componentKey: string; modelId: number | null; label: string; status: 'ACTIVE' | 'DISABLED'; version: number }
const pageRegistry = ref<PageRegistryRecord[]>([])
const pageRegistryLoading = ref(false)
const pageRegistryError = ref('')
const pageRegistryMessage = ref('')
const menuRecords = ref<MenuRecord[]>([])
const menuLoading = ref(false)
const menuError = ref('')
const menuMessage = ref('')
const availableMenuPageKeys = computed(() => pageRegistry.value
  .filter((page) => page.status === 'ACTIVE' && !menuRecords.value.some((item) => item.pageKey === page.pageKey))
  .map((page) => page.pageKey))
type MenuTreeRow = MenuRecord & { depth: number; parentLabel: string | null }
const menuTreeRows = computed<MenuTreeRow[]>(() => {
  const children = new Map<number | null, MenuRecord[]>()
  for (const item of menuRecords.value) {
    const siblings = children.get(item.parentId) ?? []
    siblings.push(item)
    children.set(item.parentId, siblings)
  }
  for (const siblings of children.values()) siblings.sort((a, b) => a.sortOrder - b.sortOrder || a.id - b.id)
  const rows: MenuTreeRow[] = []
  const visited = new Set<number>()
  const append = (item: MenuRecord, depth: number) => {
    if (visited.has(item.id)) return
    visited.add(item.id)
    const parentLabel = item.parentId === null ? null
      : menuRecords.value.find((candidate) => candidate.id === item.parentId)?.label ?? '父级缺失'
    rows.push({ ...item, depth, parentLabel })
    for (const child of children.get(item.id) ?? []) append(child, depth + 1)
  }
  for (const root of children.get(null) ?? []) append(root, 0)
  // Keep malformed legacy rows visible to administrators rather than silently hiding them.
  for (const item of menuRecords.value) append(item, 0)
  return rows
})
type UserSession = { sessionToken: string; createdAt: string; lastSeenAt: string; expiresAt: string; ipAddress: string | null; userAgent: string | null; revoked: boolean; current: boolean }
const userSessions = ref<UserSession[]>([])
const sessionsLoading = ref(false)
const sessionsError = ref('')
const sessionsMessage = ref('')
const sessionRevoking = ref<string | null>(null)
const mfaStatus = ref<MfaStatus | null>(null)
const mfaStatusLoading = ref(false)
const mfaBusy = ref(false)
const mfaError = ref('')
const mfaMessage = ref('')
const mfaSecret = ref('')
const mfaProvisioningUri = ref('')
const mfaConfirmCode = ref('')
const mfaActivateCode = ref('')
const recoveryCodes = ref<string[]>([])
const recoveryCodesVisible = ref(false)
const recoveryRotateOpen = ref(false)
const recoveryRotateCode = ref('')
const mfaResetOpen = ref(false)
const mfaResetCode = ref('')
const mfaActivationPendingLogout = ref(false)

type Role = { roleCode: string; roleName: string; privileged: boolean; status: 'ACTIVE' | 'DISABLED'; permissionCount: number }
type Permission = { permissionCode: string; permissionName: string; resourceCode: string; actionCode: string; description: string }
type RoleDetail = { role: Role; permissions: Permission[] }
type RoleDataScope = { roleCode: string; scopeType: 'ALL' | 'DEPARTMENT' | 'DEPARTMENT_TREE' | 'SELF'; privileged: boolean }
const roleDataScope = ref<RoleDataScope | null>(null)
const selectedDataScope = ref<RoleDataScope['scopeType']>('SELF')
const roles = ref<Role[]>([])
const permissions = ref<Permission[]>([])
const selectedRole = ref<RoleDetail | null>(null)
const roleLoading = ref(false)
const roleSaving = ref(false)
const roleError = ref('')
const roleMessage = ref('')
const roleCatalogLoaded = ref(false)
const assignedPermissionCodes = computed(() => new Set(selectedRole.value?.permissions.map((item) => item.permissionCode) ?? []))

async function loadRoles() {
  roleLoading.value = true
  roleError.value = ''
  try {
    const [roleResponse, permissionResponse] = await Promise.all([
      fetch('/api/v1/security/roles', { credentials: 'same-origin', headers: { Accept: 'application/json' } }),
      fetch('/api/v1/security/permissions', { credentials: 'same-origin', headers: { Accept: 'application/json' } }),
    ])
    const roleBody = await roleResponse.json() as ApiEnvelope<Role[]>
    const permissionBody = await permissionResponse.json() as ApiEnvelope<Permission[]>
    if (!roleResponse.ok || !roleBody.success) throw new Error(roleBody.message || '角色列表读取失败，请检查角色查看权限。')
    if (!permissionResponse.ok || !permissionBody.success) throw new Error(permissionBody.message || '权限目录读取失败。')
    roles.value = roleBody.data
    permissions.value = permissionBody.data
    roleCatalogLoaded.value = true
    if (selectedRole.value) await loadRoleDetail(selectedRole.value.role.roleCode)
  } catch (cause) {
    roleError.value = cause instanceof Error ? cause.message : '暂时无法读取角色与权限目录。'
  } finally {
    roleLoading.value = false
  }
}
async function loadRoleDetail(roleCode: string) {
  roleError.value = ''
  roleMessage.value = ''
  try {
    const response = await fetch(`/api/v1/security/roles/${encodeURIComponent(roleCode)}`, {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const [body, scopeResponse] = await Promise.all([
      response.json() as Promise<ApiEnvelope<RoleDetail>>,
      fetch(`/api/v1/security/roles/${encodeURIComponent(roleCode)}/data-scope`, {
        credentials: 'same-origin', headers: { Accept: 'application/json' },
      }),
    ])
    if (!response.ok || !body.success) throw new Error(body.message || '角色详情读取失败。')
    const scopeBody = await scopeResponse.json() as ApiEnvelope<RoleDataScope>
    if (!scopeResponse.ok || !scopeBody.success) throw new Error(scopeBody.message || '角色数据范围读取失败。')
    selectedRole.value = body.data
    roleDataScope.value = scopeBody.data
    selectedDataScope.value = scopeBody.data.scopeType
  } catch (cause) {
    selectedRole.value = null
    roleError.value = cause instanceof Error ? cause.message : '暂时无法读取角色详情。'
  }
}
async function saveRoleDataScope() {
  const role = selectedRole.value?.role
  if (!role || role.privileged || roleSaving.value || !roleDataScope.value) return
  roleSaving.value = true
  roleError.value = ''
  roleMessage.value = ''
  try {
    const csrf = await csrfHeaders()
    const response = await fetch(`/api/v1/security/roles/${encodeURIComponent(role.roleCode)}/data-scope`, {
      method: 'PUT', credentials: 'same-origin',
      headers: csrf,
      body: JSON.stringify({ scopeType: selectedDataScope.value }),
    })
    const body = await response.json() as ApiEnvelope<boolean>
    if (!response.ok || !body.success) throw new Error(body.message || '数据范围保存失败。')
    roleMessage.value = body.data ? '数据范围已更新，变更已写入安全审计。' : '数据范围没有变化。'
    await loadRoleDetail(role.roleCode)
  } catch (cause) {
    roleError.value = cause instanceof Error ? cause.message : '数据范围保存失败，请稍后重试。'
  } finally {
    roleSaving.value = false
  }
}
async function changeRolePermission(permission: Permission, grant: boolean) {
  const role = selectedRole.value?.role
  if (!role || role.privileged || roleSaving.value) return
  const verb = grant ? '授予' : '撤销'
  if (!grant && !window.confirm(`确定从“${role.roleName}”撤销“${permission.permissionName}”权限吗？`)) return
  roleSaving.value = true
  roleError.value = ''
  roleMessage.value = ''
  try {
    const csrfResponse = await fetch('/api/v1/security/csrf', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    if (!csrfResponse.ok) throw new Error('无法取得安全校验令牌，请刷新页面后重试。')
    const csrf = await csrfResponse.json() as { headerName: string; token: string }
    const url = `/api/v1/security/roles/${encodeURIComponent(role.roleCode)}/permissions/${encodeURIComponent(permission.permissionCode)}`
    const response = await fetch(url, {
      method: grant ? 'PUT' : 'DELETE',
      credentials: 'same-origin',
      headers: { Accept: 'application/json', 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
    })
    const body = await response.json() as ApiEnvelope<{ changed: boolean }>
    if (!response.ok || !body.success) throw new Error(body.message || `${verb}权限失败（HTTP ${response.status}）`)
    roleMessage.value = body.data.changed ? `已${verb}“${permission.permissionName}”，操作已写入安全审计。` : '权限状态没有变化，无需重复操作。'
    await loadRoleDetail(role.roleCode)
    await loadRoles()
  } catch (cause) {
    roleError.value = cause instanceof Error ? cause.message : `${verb}权限失败，请稍后重试。`
  } finally {
    roleSaving.value = false
  }
}
async function changeRoleStatus(role: Role) {
  if (role.privileged || roleSaving.value) return
  const nextStatus = role.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE'
  const action = nextStatus === 'DISABLED' ? '停用' : '启用'
  const warning = nextStatus === 'DISABLED'
    ? '停用后，该角色的权限将立即失效，且不能再分配给用户。已有角色分配仍可撤销。'
    : '启用后，已分配该角色的用户将重新获得对应权限。'
  if (!window.confirm(`确定${action}角色“${role.roleName}”吗？${warning}`)) return
  roleSaving.value = true
  roleError.value = ''
  roleMessage.value = ''
  try {
    const csrfResponse = await fetch('/api/v1/security/csrf', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    if (!csrfResponse.ok) throw new Error('无法取得安全校验令牌，请刷新页面后重试。')
    const csrf = await csrfResponse.json() as { headerName: string; token: string }
    const response = await fetch(`/api/v1/security/roles/${encodeURIComponent(role.roleCode)}/status`, {
      method: 'PATCH',
      credentials: 'same-origin',
      headers: { Accept: 'application/json', 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
      body: JSON.stringify({ status: nextStatus }),
    })
    const body = await response.json() as ApiEnvelope<{ changed: boolean }>
    if (!response.ok || !body.success) throw new Error(body.message || `${action}角色失败（HTTP ${response.status}）`)
    await loadRoles()
    roleMessage.value = body.data.changed
      ? `已${action}角色“${role.roleName}”，状态变更已写入安全审计。`
      : '角色状态没有变化，无需重复操作。'
  } catch (cause) {
    roleError.value = cause instanceof Error ? cause.message : `${action}角色失败，请稍后重试。`
  } finally {
    roleSaving.value = false
  }
}
const permissionGroups = computed(() => {
  const groups = new Map<string, Permission[]>()
  for (const permission of permissions.value) {
    const current = groups.get(permission.resourceCode) ?? []
    current.push(permission)
    groups.set(permission.resourceCode, current)
  }
  return [...groups.entries()]
})

async function loadUserSessions() {
  sessionsLoading.value = true
  sessionsError.value = ''
  sessionsMessage.value = ''
  try {
    const response = await fetch('/api/v1/security/sessions', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<UserSession[]>
    if (!response.ok || !body.success) throw new Error(body.message || '会话列表读取失败。')
    userSessions.value = body.data
  } catch (cause) {
    sessionsError.value = cause instanceof Error ? cause.message : '会话列表暂时不可用。'
  } finally {
    sessionsLoading.value = false
  }
}

async function revokeUserSession(session: UserSession) {
  if (sessionRevoking.value) return
  const prompt = session.current
    ? '确定注销当前会话吗？操作成功后将立即退出登录。'
    : '确定撤销此会话吗？目标会话将在下一次请求时被强制退出。'
  if (!window.confirm(prompt)) return
  sessionRevoking.value = session.sessionToken
  sessionsError.value = ''
  sessionsMessage.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/security/sessions/' + session.sessionToken + '/revoke', {
      method: 'POST', credentials: 'same-origin', headers, body: '{}',
    })
    const body = await response.json() as ApiEnvelope<boolean>
    if (!response.ok || !body.success) throw new Error(body.message || '会话撤销失败。')
    if (!body.data) throw new Error('会话不存在、已过期或已撤销，请刷新列表。')
    if (session.current) {
      window.location.reload()
      return
    }
    sessionsMessage.value = '会话已撤销。目标设备下次访问 Duno 时将被要求重新登录。'
    await loadUserSessions()
  } catch (cause) {
    sessionsError.value = cause instanceof Error ? cause.message : '会话撤销失败，请稍后重试。'
  } finally {
    sessionRevoking.value = null
  }
}

async function loadMfaStatus() {
  mfaStatusLoading.value = true
  mfaError.value = ''
  try {
    const response = await fetch('/api/v1/security/mfa/status', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<MfaStatus>
    if (!response.ok || !body.success) throw new Error(body.message || '无法读取多因素认证状态。')
    mfaStatus.value = body.data
  } catch (cause) {
    mfaError.value = cause instanceof Error ? cause.message : '暂时无法读取多因素认证状态。'
  } finally {
    mfaStatusLoading.value = false
  }
}

async function beginMfaEnrollment() {
  if (mfaBusy.value) return
  mfaBusy.value = true
  mfaError.value = ''
  mfaMessage.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/security/mfa/enrollment', {
      method: 'POST', credentials: 'same-origin', headers, body: '{}',
    })
    const body = await response.json() as ApiEnvelope<{ secret: string; provisioningUri: string; expiresAt: string }>
    if (!response.ok || !body.success || !body.data) throw new Error(body.message || '无法开始多因素认证绑定。')
    mfaSecret.value = body.data.secret
    mfaProvisioningUri.value = body.data.provisioningUri
    mfaConfirmCode.value = ''
    mfaMessage.value = '绑定密钥已生成，请在认证器中添加 Duno 账户，并在有效期内完成验证。'
    await loadMfaStatus()
  } catch (cause) {
    mfaError.value = cause instanceof Error ? cause.message : '开始绑定失败，请稍后重试。'
  } finally {
    mfaBusy.value = false
  }
}

async function copyMfaSecret() {
  if (!mfaSecret.value) return
  try {
    await navigator.clipboard.writeText(mfaSecret.value)
    mfaMessage.value = '绑定密钥已复制，请只粘贴到可信的认证器应用中。'
  } catch {
    mfaError.value = '复制失败，请检查浏览器剪贴板权限。'
  }
}

async function confirmMfaEnrollment() {
  if (mfaBusy.value) return
  const code = mfaConfirmCode.value.trim()
  if (!/^\d{6}$/.test(code)) {
    mfaError.value = '请输入认证器当前显示的6位数字。'
    return
  }
  mfaBusy.value = true
  mfaError.value = ''
  mfaMessage.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/security/mfa/enrollment/confirm', {
      method: 'POST', credentials: 'same-origin', headers, body: JSON.stringify({ code }),
    })
    const body = await response.json() as ApiEnvelope<null>
    if (!response.ok || !body.success) throw new Error(body.message || '绑定验证失败，请检查验证码。')
    mfaSecret.value = ''
    mfaProvisioningUri.value = ''
    mfaConfirmCode.value = ''
    mfaMessage.value = '绑定验证成功。多因素认证尚未启用，请继续完成启用验证。'
    await loadMfaStatus()
  } catch (cause) {
    mfaError.value = cause instanceof Error ? cause.message : '绑定验证失败，请稍后重试。'
  } finally {
    mfaBusy.value = false
  }
}

async function activateMfa() {
  if (mfaBusy.value) return
  const code = mfaActivateCode.value.trim()
  if (!/^\d{6}$/.test(code)) {
    mfaError.value = '请输入认证器当前显示的6位数字。'
    return
  }
  mfaBusy.value = true
  mfaError.value = ''
  mfaMessage.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/security/mfa/activate', {
      method: 'POST', credentials: 'same-origin', headers, body: JSON.stringify({ code }),
    })
    const body = await response.json() as ApiEnvelope<{ recoveryCodes: string[] }>
    if (!response.ok || !body.success || !body.data) throw new Error(body.message || '启用多因素认证失败。')
    recoveryCodes.value = body.data.recoveryCodes
    recoveryCodesVisible.value = true
    mfaStatus.value = { enabled: true, confirmed: true, pending: false, pendingExpiresAt: null }
    mfaActivationPendingLogout.value = true
    mfaActivateCode.value = ''
    mfaMessage.value = '多因素认证已启用。请立即保存以下一次性恢复码；离开此页面后将无法再次查看。'
  } catch (cause) {
    mfaError.value = cause instanceof Error ? cause.message : '启用多因素认证失败，请稍后重试。'
  } finally {
    mfaBusy.value = false
  }
}

async function resetMfaAuthenticator() {
  if (mfaBusy.value) return
  if (!window.confirm('这将立即停用旧认证器并撤销所有旧恢复码。你必须重新绑定并启用 MFA。确定继续吗？')) return
  const factor = mfaResetCode.value.trim()
  if (!/^\d{6}$/.test(factor) && !/^[A-Za-z0-9_-]{32}$/.test(factor)) {
    mfaError.value = '请输入6位动态验证码或32位未使用的恢复码。'
    return
  }
  mfaBusy.value = true
  mfaError.value = ''
  mfaMessage.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/security/mfa/recovery/reset-authenticator', {
      method: 'POST', credentials: 'same-origin', headers, body: JSON.stringify({ code: factor }),
    })
    const body = await response.json() as ApiEnvelope<{ secret: string; provisioningUri: string; expiresAt: string }>
    if (!response.ok || !body.success || !body.data) throw new Error(body.message || '认证器重置失败。')
    mfaSecret.value = body.data.secret
    mfaProvisioningUri.value = body.data.provisioningUri
    mfaConfirmCode.value = ''
    mfaResetCode.value = ''
    mfaResetOpen.value = false
    mfaStatus.value = { enabled: false, confirmed: false, pending: true, pendingExpiresAt: body.data.expiresAt }
    mfaMessage.value = '身份验证成功，旧认证器与恢复码已失效。请立即添加新密钥，并重新完成绑定确认和启用。'
  } catch (cause) {
    mfaError.value = cause instanceof Error ? cause.message : '认证器重置失败，请稍后重试。'
  } finally {
    mfaBusy.value = false
  }
}

async function rotateRecoveryCodes() {
  if (mfaBusy.value) return
  if (!window.confirm('轮换后旧恢复码会立即全部失效，新恢复码只展示一次。确定继续吗？')) return
  const factor = recoveryRotateCode.value.trim()
  if (!/^\d{6}$/.test(factor) && !/^[A-Za-z0-9_-]{32}$/.test(factor)) {
    mfaError.value = '请输入6位动态验证码或32位未使用的恢复码。'
    return
  }
  mfaBusy.value = true
  mfaError.value = ''
  mfaMessage.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/security/mfa/recovery-codes/rotate', {
      method: 'POST', credentials: 'same-origin', headers, body: JSON.stringify({ code: factor }),
    })
    const body = await response.json() as ApiEnvelope<{ recoveryCodes: string[] }>
    if (!response.ok || !body.success || !body.data) throw new Error(body.message || '恢复码轮换失败。')
    recoveryCodes.value = body.data.recoveryCodes
    recoveryCodesVisible.value = true
    mfaActivationPendingLogout.value = false
    recoveryRotateOpen.value = false
    recoveryRotateCode.value = ''
    mfaMessage.value = '恢复码已轮换，旧恢复码全部失效。请立即保存新恢复码。'
  } catch (cause) {
    mfaError.value = cause instanceof Error ? cause.message : '恢复码轮换失败，请稍后重试。'
  } finally {
    mfaBusy.value = false
  }
}

async function copyRecoveryCodes() {
  if (!recoveryCodes.value.length) return
  try {
    await navigator.clipboard.writeText(recoveryCodes.value.join('\n'))
    mfaMessage.value = '恢复码已复制。请将其保存在安全位置。'
  } catch {
    mfaError.value = '复制失败，请检查浏览器剪贴板权限。'
  }
}

function finishMfaActivation() {
  window.location.reload()
}

async function loadUsers() {
  loading.value = true
  error.value = ''
  const params = new URLSearchParams({ page: String(page.value), size: String(pageSize) })
  if (keyword.value.trim()) params.set('keyword', keyword.value.trim())
  if (status.value) params.set('status', status.value)
  try {
    const response = await fetch(`/api/v1/identity/users?${params.toString()}`, {
      credentials: 'same-origin',
      headers: { Accept: 'application/json' },
    })
    const contentType = response.headers.get('content-type') ?? ''
    if (contentType.includes('text/html')) {
      throw new Error('当前尚未登录，或登录会话已失效。请先通过服务端登录后再访问用户目录。')
    }
    const body = await response.json() as ApiEnvelope<UserPage>
    traceId.value = body.traceId ?? ''
    if (!response.ok || !body.success) {
      if (response.status === 401 || response.status === 403) {
        throw new Error(response.status === 401 ? '登录状态无效，请重新登录。' : '当前账号没有查看用户目录的权限。')
      }
      throw new Error(body.message || `请求失败（HTTP ${response.status}）`)
    }
    users.value = body.data.items
    total.value = body.data.total
    loaded.value = true
  } catch (cause) {
    users.value = []
    total.value = 0
    error.value = cause instanceof Error ? cause.message : '暂时无法连接服务，请稍后重试。'
  } finally {
    loading.value = false
  }
}

function searchUsers() {
  page.value = 0
  void loadUsers()
}
function changePage(next: number) {
  if (next < 0 || next >= pageCount.value || loading.value) return
  page.value = next
  void loadUsers()
}

function showCreateUser() {
  createUserError.value = ''
  newUsername.value = ''
  newDisplayName.value = ''
  setupLink.value = ''
  setupTokenCopied.value = false
  newDepartmentId.value = ''
  if (!organizationLoaded.value) void loadOrganization()
  createUserOpen.value = true
}
async function createUser() {
  if (createUserLoading.value) return
  createUserError.value = ''
  if (!newUsername.value.trim() || !newDisplayName.value.trim()) {
    createUserError.value = '请填写用户名和姓名。'
    return
  }
  createUserLoading.value = true
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/identity/users', {
      method: 'POST', credentials: 'same-origin', headers,
      body: JSON.stringify({ username: newUsername.value, displayName: newDisplayName.value,
        departmentId: newDepartmentId.value ? Number(newDepartmentId.value) : null }),
    })
    const body = await response.json() as ApiEnvelope<{ userId: number; setupToken: string; expiresInHours: number }>
    if (!response.ok || !body.success || !body.data) throw new Error(body.message || `创建用户失败（HTTP ${response.status}）`)
    setupLink.value = `${window.location.origin}/#setup=${encodeURIComponent(body.data.setupToken)}`
    setupTokenCopied.value = false
    actionMessage.value = `用户已创建（编号 #${body.data.userId}），初始化链接24小时内有效，仅本次展示。`
    page.value = 0
    await loadUsers()
  } catch (cause) {
    createUserError.value = cause instanceof Error ? cause.message : '创建用户失败，请稍后重试。'
  } finally {
    createUserLoading.value = false
  }
}
async function reissueSetupLink() {
  if (!selectedUser.value || selectedUser.value.status !== 'PENDING' || setupTokenLoading.value) return
  setupTokenLoading.value = true
  detailError.value = ''
  setupLink.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch(`/api/v1/identity/users/${selectedUser.value.id}/setup-token`, {
      method: 'POST', credentials: 'same-origin', headers, body: '{}',
    })
    const body = await response.json() as ApiEnvelope<{ userId: number; setupToken: string; expiresInHours: number }>
    if (!response.ok || !body.success || !body.data) throw new Error(body.message || '重新签发初始化链接失败。')
    setupLink.value = `${window.location.origin}/#setup=${encodeURIComponent(body.data.setupToken)}`
    setupTokenCopied.value = false
    actionMessage.value = '新的初始化链接已签发，旧链接立即失效。请通过受控渠道交付。'
  } catch (cause) {
    detailError.value = cause instanceof Error ? cause.message : '重新签发失败，请稍后重试。'
  } finally {
    setupTokenLoading.value = false
  }
}

async function copySetupLink() {
  if (!setupLink.value) return
  try {
    await navigator.clipboard.writeText(setupLink.value)
    setupTokenCopied.value = true
  } catch {
    createUserError.value = '复制失败，请检查浏览器剪贴板权限。'
  }
}

async function saveUserProfile() {
  const user = selectedUser.value
  if (!user || profileSaving.value || !profileName.value.trim()) return
  profileSaving.value = true
  detailError.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch(`/api/v1/identity/users/${user.id}/profile`, {
      method: 'PATCH', credentials: 'same-origin', headers,
      body: JSON.stringify({ displayName: profileName.value }),
    })
    const body = await response.json() as ApiEnvelope<boolean>
    if (!response.ok || !body.success) throw new Error(body.message || '保存用户资料失败。')
    actionMessage.value = body.data ? '用户资料已保存并记录审计。' : '资料没有变化。'
    await refreshSelectedUser()
    await loadUsers()
  } catch (cause) {
    detailError.value = cause instanceof Error ? cause.message : '保存用户资料失败。'
  } finally {
    profileSaving.value = false
  }
}

async function openUser(user: User) {
  selectedUser.value = null
  detailError.value = ''
  actionMessage.value = ''
  roleToAssign.value = ''
  positionToAssign.value = ''
  departmentToAssign.value = ''
  if (!roleCatalogLoaded.value) void loadRoles()
  if (!organizationLoaded.value) void loadOrganization()
  detailLoading.value = true
  try {
    const response = await fetch(`/api/v1/identity/users/${user.id}`, {
      credentials: 'same-origin',
      headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<User>
    if (!response.ok || !body.success) throw new Error(body.message || (response.status === 403 ? '没有查看该用户详情的权限。' : '用户详情读取失败。'))
    selectedUser.value = body.data
    profileName.value = body.data.displayName
  } catch (cause) {
    detailError.value = cause instanceof Error ? cause.message : '暂时无法读取用户详情。'
  } finally {
    detailLoading.value = false
  }
}


const roleToAssign = ref('')
const positionToAssign = ref('')
const assignmentLoading = ref(false)
async function refreshSelectedUser() {
  if (!selectedUser.value) return
  const id = selectedUser.value.id
  const response = await fetch(`/api/v1/identity/users/${id}`, { credentials: 'same-origin', headers: { Accept: 'application/json' } })
  const body = await response.json() as ApiEnvelope<User>
  if (!response.ok || !body.success) throw new Error(body.message || '刷新用户详情失败。')
  selectedUser.value = body.data
}

const departmentToAssign = ref('')
async function changeUserDepartment() {
  const user = selectedUser.value
  const departmentId = Number(departmentToAssign.value)
  if (!user || !Number.isSafeInteger(departmentId) || departmentId < 1 || assignmentLoading.value) return
  const target = departments.value.find(item => item.id === departmentId && item.status === 'ACTIVE')
  if (!target) { detailError.value = '请选择有效的启用部门。'; return }
  if (!window.confirm(`确定将用户“${user.username}”调整到部门“${target.departmentName}”吗？现有岗位可能因部门归属不匹配而无法继续使用。`)) return
  assignmentLoading.value = true
  actionMessage.value = ''
  detailError.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch(`/api/v1/identity/users/${user.id}/department`, {
      method: 'PATCH', credentials: 'same-origin', headers, body: JSON.stringify({ departmentId }),
    })
    const body = await response.json() as ApiEnvelope<boolean>
    if (!response.ok || !body.success) throw new Error(body.message || `部门调整失败（HTTP ${response.status}）`)
    actionMessage.value = body.data ? '部门已调整，变更已记录安全审计。' : '用户已属于该部门，无需重复调整。'
    await refreshSelectedUser()
    await loadUsers()
    await loadOrganization()
    departmentToAssign.value = ''
  } catch (cause) {
    detailError.value = cause instanceof Error ? cause.message : '部门调整失败，请稍后重试。'
  } finally {
    assignmentLoading.value = false
  }
}

async function changeUserAssignment(kind: 'roles' | 'positions', assign: boolean) {
  const user = selectedUser.value
  if (!user || assignmentLoading.value) return
  const code = kind === 'roles' ? roleToAssign.value : positionToAssign.value
  if (!code) return
  const label = kind === 'roles' ? '角色' : '岗位'
  if (!assign && !window.confirm(`确定从用户“${user.username}”撤销${label}“${code}”吗？`)) return
  assignmentLoading.value = true
  actionMessage.value = ''
  detailError.value = ''
  try {
    const headers = await csrfHeaders()
    const url = `/api/v1/identity/users/${user.id}/${kind}/${encodeURIComponent(code)}`
    const response = await fetch(url, { method: assign ? 'PUT' : 'DELETE', credentials: 'same-origin', headers })
    const body = await response.json() as ApiEnvelope<boolean>
    if (!response.ok || !body.success) throw new Error(body.message || `${label}${assign ? '分配' : '撤销'}失败（HTTP ${response.status}）`)
    actionMessage.value = body.data ? `${label}已${assign ? '分配' : '撤销'}，操作已记录安全审计。` : '关联关系没有变化，无需重复操作。'
    await refreshSelectedUser()
    await loadUsers()
    if (kind === 'roles') roleToAssign.value = ''
    else positionToAssign.value = ''
  } catch (cause) {
    detailError.value = cause instanceof Error ? cause.message : `${label}操作失败，请稍后重试。`
  } finally {
    assignmentLoading.value = false
  }
}

async function unlockUserLogin() {
  if (!selectedUser.value || selectedUser.value.status !== 'ACTIVE' || loginUnlockLoading.value) return
  if (!window.confirm(`确定解除用户“${selectedUser.value.username}”的登录临时锁定并清零失败次数吗？`)) return
  loginUnlockLoading.value = true
  detailError.value = ''
  actionMessage.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch(`/api/v1/identity/users/${selectedUser.value.id}/unlock`, {
      method: 'POST', credentials: 'same-origin', headers, body: '{}',
    })
    const body = await response.json() as ApiEnvelope<boolean>
    if (!response.ok || !body.success) throw new Error(body.message || '解除登录锁定失败。')
    actionMessage.value = body.data ? '登录临时锁定已解除，失败次数已清零。' : '账号当前没有待解除的登录锁定。'
  } catch (cause) {
    detailError.value = cause instanceof Error ? cause.message : '解除登录锁定失败，请稍后重试。'
  } finally {
    loginUnlockLoading.value = false
  }
}

async function changeUserStatus() {
  if (!selectedUser.value || mutationLoading.value) return
  const targetStatus = selectedUser.value.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE'
  const action = targetStatus === 'DISABLED' ? '停用' : '启用'
  if (!window.confirm(`确定要${action}用户“${selectedUser.value.username}”吗？`)) return
  mutationLoading.value = true
  actionMessage.value = ''
  detailError.value = ''
  try {
    const csrfResponse = await fetch('/api/v1/security/csrf', {
      credentials: 'same-origin',
      headers: { Accept: 'application/json' },
    })
    if (!csrfResponse.ok) throw new Error('无法取得安全校验令牌，请刷新页面后重试。')
    const csrf = await csrfResponse.json() as { headerName: string; token: string }
    const response = await fetch(`/api/v1/identity/users/${selectedUser.value.id}/status`, {
      method: 'PATCH',
      credentials: 'same-origin',
      headers: {
        Accept: 'application/json',
        'Content-Type': 'application/json',
        [csrf.headerName]: csrf.token,
      },
      body: JSON.stringify({ status: targetStatus }),
    })
    const body = await response.json() as ApiEnvelope<boolean>
    if (!response.ok || !body.success) {
      if (response.status === 403) throw new Error('操作被拒绝：请确认账号拥有用户管理权限，且安全校验令牌有效。')
      throw new Error(body.message || `${action}失败（HTTP ${response.status}）`)
    }
    selectedUser.value = { ...selectedUser.value, status: targetStatus }
    actionMessage.value = body.data ? `用户已${action}，变更已记录审计。` : `用户状态未变化，无需重复操作。`
    await loadUsers()
  } catch (cause) {
    detailError.value = cause instanceof Error ? cause.message : `${action}失败，请稍后重试。`
  } finally {
    mutationLoading.value = false
  }
}


type DataModelSummary = {
  id: number; modelCode: string; modelName: string; description: string
  status: 'DRAFT' | 'ARCHIVED'; version: number; fieldCount: number; updatedAt: string
}
type DataModelField = {
  fieldCode: string; fieldName: string; fieldType: 'STRING' | 'TEXT' | 'INTEGER' | 'DECIMAL' | 'BOOLEAN' | 'DATE' | 'DATETIME'
  required: boolean; uniqueValue: boolean; lengthLimit: number | null; sortOrder: number
  sensitive: boolean
}
type DataModelDetail = { model: DataModelSummary; fields: DataModelField[] }
type ModelRelation = { relationCode: string; targetModelId: number; sourceFieldCode: string; targetFieldCode: string; onDelete: string; onUpdate: string; sortOrder: number }
type RelationSqlPreview = { statements: string[]; notes: string[] }
type RelationSchemaDrift = { modelId: number; status: string; releaseIntegrityVerified: boolean; differences: { constraintName: string; status: string; expectedSourceTable: string; actualSourceTable: string | null; expectedTargetTable: string; actualTargetTable: string | null; expectedSourceField: string; actualSourceField: string | null; expectedTargetField: string; actualTargetField: string | null; expectedOnDelete: string; actualOnDelete: string | null; expectedOnUpdate: string; actualOnUpdate: string | null }[]; notes: string[] }
type ModelSqlPreview = { tableName: string; sql: string; notes: string[] }
type ModelMigrationRecord = { id: number; modelId: number; fromRelease: number; targetDraftVersion: number; tableName: string; planSha256: string; integrityVerified: boolean; created: boolean; snapshot: string }
type ModelMigrationApproval = { id: number; migrationRecordId: number; modelId: number; planSha256: string; decision: 'APPROVED' | 'REJECTED'; decidedBy: number; decidedAt: string; expiresAt: string | null; decisionNote: string; valid: boolean }
type ModelMigrationPreflight = { id: number; migrationRecordId: number; modelId: number; planSha256: string; preflightSha256: string; integrityVerified: boolean; approvalValid: boolean; draftCurrent: boolean; reviewReady: boolean; executionEnabled: boolean; blockers: string[]; recordedAt: string; expiresAt: string; snapshot: string }
type ModelMigrationPreflightHistoryItem = { id: number; migrationRecordId: number; modelId: number; planSha256: string; preflightSha256: string; integrityVerified: boolean; reviewReady: boolean; latest: boolean; recordedBy: number; recordedAt: string; expiresAt: string; withinValidityWindow: boolean; blockers: string[]; snapshot: string }
type ModelMigrationTask = { id: number; migrationRecordId: number; modelId: number; planSha256: string; status: 'PREPARED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED'; executionEnabled: boolean; created: boolean }
type ModelMigrationTaskEvent = { id: number; taskId: number; eventType: string; fromStatus: string | null; toStatus: string; actorUserId: number; detail: string; occurredAt: string }
type ModelMigrationExecutionAttempt = { id: number; taskId: number; idempotencyKey: string; requestedOperation: string; outcome: string; reason: string; actorUserId: number; recordedAt: string }
type ModelMigrationTaskInspection = { taskId: number; migrationRecordId: number; modelId: number; planSha256: string; status: string; integrityVerified: boolean; approvalValid: boolean; approvalIndependent: boolean; taskCreatorIndependent: boolean; draftCurrent: boolean; executionEnabled: boolean; executionAvailable: boolean; installReleaseNumber: number | null; installReleaseSha256: string | null; installTableName: string | null; installManifestSha256: string | null; installManifestBound: boolean; installManifestIntegrityVerified: boolean; installDatabaseName: string | null; installSchemaName: string | null; installManifestBoundAt: string | null; installManifestStatementCount: number; approvalExpiresAt: string | null; blockers: string[] }
type ModelInstallManifestBinding = { taskId: number; modelId: number; releaseNumber: number; installManifestSha256: string; databaseName: string; targetSchema: string | null; statementCount: number; integrityVerified: boolean; executionAvailable: boolean; newlyBound: boolean }
type ModelMigrationPlan = {
  fromRelease: number; draftVersion: number; tableName: string
  changes: { operation: string; fieldCode: string; previousType: string | null; nextType: string | null; risk: string; explanation: string }[]
  safeSqlSuggestions: string[]; manualReviewRequired: boolean; notes: string[]
}
type ModelRelease = { releaseNumber: number; sourceModelVersion: number; tableName: string; sqlSha256: string; snapshot: string; releasedAt: string; integrityVerified: boolean }
type DeletedModelRecord = { recordId: number; recordVersion: number; deletedAt: string; deletedBy: number; stateVersion: number }
type DeletedModelRecordPage = { modelId: number; modelCode: string; releaseNumber: number; page: number; pageSize: number; total: number; records: DeletedModelRecord[] }
type RecordLifecycleHistoryEvent = { eventId: number; eventType: string; actorUserId: number | null; occurredAt: string; recordVersion: number; chainPosition: number; eventHash: string }
type RecordLifecycleHistoryPage = { modelId: number; recordId: number; page: number; pageSize: number; total: number; events: RecordLifecycleHistoryEvent[] }
type RetentionPolicyHistoryItem = {
  id: number; modelId: number; version: number; minimumAgeDays: number; proposedBy: number
  proposedAt: string; reason: string; approvalId: number | null; decision: 'APPROVED' | 'REJECTED' | null
  decidedBy: number | null; decidedAt: string | null; decisionNote: string | null
}
type RetentionPolicyOverview = {
  modelId: number; effectivePolicy: RetentionPolicyHistoryItem | null
  history: RetentionPolicyHistoryItem[]
}
type CleanupBatch = {
  id: number; modelId: number; retentionPolicyVersionId: number; policyVersion: number
  releaseNumber: number; releaseSha256: string; minimumAgeDays: number; snapshotSha256: string
  candidateCount: number; requestedBy: number; requestedAt: string
  decision: 'APPROVED' | 'REJECTED' | null; decidedBy: number | null; decidedAt: string | null
  candidates: { recordId: number; recordVersion: number; deletedAt: string; deletedBy: number
    stateVersion: number; auditEventId: number; auditEventHash: string }[]
}
type CleanupPreflight = {
  id: number; cleanupBatchId: number; modelId: number; cleanupBatchDecisionId: number | null
  retentionPolicyVersionId: number; releaseNumber: number; releaseSha256: string
  approvedSnapshotSha256: string; checkedSnapshotSha256: string; checkedCandidateCount: number
  status: 'READY_FOR_REVIEW' | 'BLOCKED'; blockers: string[]; performedBy: number
  performedAt: string; physicalDeletionEnabled: false
}
type CleanupExecutionAuthorization = {
  id: number; cleanupBatchId: number; cleanupPreflightId: number; cleanupBatchDecisionId: number
  candidateCount: number; authorizedBy: number; authorizedAt: string; authorizationNote: string
  physicalDeletionEnabled: false; cleanupTaskId: number | null
}
type CleanupTaskSummary = {
  id: number; cleanupBatchId: number; executionAuthorizationId: number; createdBy: number
  createdAt: string; note: string; currentStatus: 'CREATED' | 'PREPARING' | 'PREPARED' | 'BLOCKED' | 'CANCELLED'
}
type CleanupTaskEvent = {
  id: number; fromStatus: string | null; toStatus: string; actorUserId: number
  occurredAt: string; note: string
}
type CleanupTaskDetail = {
  id: number; cleanupBatchId: number; executionAuthorizationId: number; createdBy: number
  authorizedBy: number; createdAt: string; note: string
  currentStatus: 'CREATED' | 'PREPARING' | 'PREPARED' | 'BLOCKED' | 'CANCELLED'
  physicalDeletionEnabled: false; events: CleanupTaskEvent[]
}
type DeletedRetentionPreview = {
  modelId: number; modelCode: string; releaseNumber: number; minimumAgeDays: number
  page: number; pageSize: number; total: number; previewOnly: boolean; executionStatus: string
  candidates: { recordId: number; recordVersion: number; deletedAt: string; deletedBy: number
    stateVersion: number; auditEventId: number; auditEventHash: string }[]
}
type ModelCrudContract = {
  modelId: number; modelCode: string; modelName: string; releaseNumber: number
  tableName: string; releaseSha256: string; basePath: string
  operations: { operation: string; method: string; path: string; behavior: string; requiredPermission: string }[]
  fields: { fieldCode: string; fieldName: string; sourceType: string; jsonType: string; requiredOnCreate: boolean; maxLength: number | null; unique: boolean; format: string | null; sensitive: boolean; readPermission: string | null; writePermission: string | null }[]
  relations: { relationCode: string; targetModelId: number; sourceFieldCode: string; targetFieldCode: string; onDelete: string; onUpdate: string }[]
  notes: string[]
}
type ModelCrudSourcePreview = {
  modelId: number; modelCode: string; releaseNumber: number; releaseSha256: string
  files: { fileName: string; language: string; sha256: string; content: string }[]
  notes: string[]
}
type ModelOpenApiPreview = {
  modelId: number; modelCode: string; releaseNumber: number; releaseSha256: string
  documentSha256: string; document: string; notes: string[]
}
type ModelReleaseDdlPlan = {
  modelId: number; releaseNumber: number; tableName: string; sqlSha256: string; installManifestSha256: string
  databaseName: string; targetSchema: string | null; schemaCreatePrivilege: boolean
  releaseIntegrityVerified: boolean; canonicalSqlVerified: boolean; releaseCurrent: boolean
  sourceTablePresent: boolean; statements: string[]
  dependencies: { targetModelId: number; targetTable: string; targetReleaseNumber: number | null; releaseIntegrityVerified: boolean; physicalTablePresent: boolean; providedByThisPlan: boolean }[]
  blockers: string[]; executionAvailable: boolean
}
const dataModels = ref<DataModelSummary[]>([])
const dataModelLoading = ref(false)
const dataModelLoaded = ref(false)
const dataModelError = ref('')
const dataModelMessage = ref('')
const modelDraftId = ref<number | null>(null)
const modelDraftCode = ref('')
const modelDraftName = ref('')
const modelDraftDescription = ref('')
const modelDraftStatus = ref<'DRAFT' | 'ARCHIVED'>('DRAFT')
const modelDraftVersion = ref(1)
const modelDraftFields = ref<DataModelField[]>([])
const modelRelations = ref<ModelRelation[]>([])
const modelRelationsLoading = ref(false)
const modelRelationsSaving = ref(false)
const modelRelationPreview = ref<RelationSqlPreview | null>(null)
const modelRelationPreviewLoading = ref(false)
const modelRelationDrift = ref<RelationSchemaDrift | null>(null)
const modelRelationDriftLoading = ref(false)
const modelSaving = ref(false)
const modelPreview = ref<ModelSqlPreview | null>(null)
const modelPreviewLoading = ref(false)
const modelMigrationPlan = ref<ModelMigrationPlan | null>(null)
const modelMigrationLoading = ref(false)
const modelMigrationRecords = ref<ModelMigrationRecord[]>([])
const modelMigrationApprovals = ref<ModelMigrationApproval[]>([])
const modelMigrationDecisionBusy = ref<number | null>(null)
const modelMigrationPreflightBusy = ref<number | null>(null)
const modelMigrationPreflights = ref<Record<number, ModelMigrationPreflight>>({})
const modelMigrationPreflightHistory = ref<Record<number, ModelMigrationPreflightHistoryItem[]>>({})
const modelMigrationPreflightHistoryBusy = ref<number | null>(null)
const modelMigrationPreflightHistoryHasMore = ref<Record<number, boolean>>({})
const modelMigrationTasks = ref<ModelMigrationTask[]>([])
const modelMigrationTaskBusy = ref<number | null>(null)
const modelMigrationTaskCancelling = ref<number | null>(null)
const modelMigrationTaskEvents = ref<Record<number, ModelMigrationTaskEvent[]>>({})
const modelMigrationTaskEventsBusy = ref<number | null>(null)
const modelMigrationExecutionAttempts = ref<Record<number, ModelMigrationExecutionAttempt[]>>({})
const modelMigrationExecutionAttemptsBusy = ref<number | null>(null)
const modelMigrationExecutionAttemptsHasMore = ref<Record<number, boolean>>({})
const modelMigrationExecutionAttemptRecording = ref<number | null>(null)
const modelMigrationTaskInspections = ref<Record<number, ModelMigrationTaskInspection>>({})
const modelMigrationTaskInspecting = ref<number | null>(null)
const modelMigrationTaskManifestBusy = ref<number | null>(null)
const modelMigrationTaskManifestBindings = ref<Record<number, ModelInstallManifestBinding>>({})
const modelMigrationRecording = ref(false)
const modelPublishing = ref(false)
const modelReleases = ref<ModelRelease[]>([])
const deletedModelRecords = ref<DeletedModelRecordPage | null>(null)
const deletedModelRecordsLoading = ref(false)
const deletedModelRecordsPage = ref(1)
const deletedModelRestoreBusy = ref<number | null>(null)
const lifecycleHistoryRecordId = ref<number | null>(null)
const lifecycleHistory = ref<RecordLifecycleHistoryPage | null>(null)
const lifecycleHistoryLoading = ref(false)
const deletedRetentionPreview = ref<DeletedRetentionPreview | null>(null)
const deletedRetentionPreviewLoading = ref(false)
const deletedRetentionMinimumAgeDays = ref(90)
const retentionPolicy = ref<RetentionPolicyOverview | null>(null)
const retentionPolicyLoading = ref(false)
const retentionPolicySaving = ref(false)
const retentionPolicyDecisionBusy = ref<number | null>(null)
const retentionPolicyProposalAgeDays = ref(90)
const retentionPolicyProposalReason = ref('')
const cleanupBatches = ref<CleanupBatch[]>([])
const cleanupBatchesLoading = ref(false)
const cleanupBatchCreating = ref(false)
const cleanupBatchDecisionBusy = ref<number | null>(null)
const selectedCleanupBatch = ref<CleanupBatch | null>(null)
const cleanupBatchDetailLoading = ref<number | null>(null)
const cleanupPreflights = ref<CleanupPreflight[]>([])
const cleanupPreflightsLoading = ref(false)
const cleanupPreflightBatchId = ref<number | null>(null)
const cleanupPreflightBusy = ref<number | null>(null)
const cleanupAuthorizations = ref<CleanupExecutionAuthorization[]>([])
const cleanupAuthorizationsLoading = ref(false)
const cleanupAuthorizationBusy = ref<number | null>(null)
const cleanupTaskCreating = ref<number | null>(null)
const cleanupTasks = ref<CleanupTaskSummary[]>([])
const cleanupTasksLoading = ref(false)
const cleanupTaskDetail = ref<CleanupTaskDetail | null>(null)
const cleanupTaskDetailLoading = ref<number | null>(null)
const cleanupTaskEventBusy = ref<number | null>(null)
const modelReleaseDdlPlan = ref<ModelReleaseDdlPlan | null>(null)
const modelReleaseDdlPlanLoading = ref<number | null>(null)
const modelCrudContract = ref<ModelCrudContract | null>(null)
const modelCrudContractLoading = ref<number | null>(null)
const modelCrudSourcePreview = ref<ModelCrudSourcePreview | null>(null)
const modelCrudSourcePreviewLoading = ref<number | null>(null)
const modelOpenApiPreview = ref<ModelOpenApiPreview | null>(null)
const modelOpenApiPreviewLoading = ref<number | null>(null)
type RuntimeRecordPage = { modelId: number; modelCode: string; releaseNumber: number; page: number; pageSize: number; total: number; records: Record<string, unknown>[]; redactedFields: string[] }
type RuntimeRelationOptions = { relationCode: string; targetModelId: number; targetFieldCode: string; labelFieldCode: string | null; page: number; pageSize: number; total: number; options: { value: unknown; label: string }[] }
type RuntimeRelationRecord = { relationCode: string; targetModelId: number; targetRecord: Record<string, unknown> | null; redactedFields: string[] }
type RuntimeRelationNavigatorNode = {
  modelId: number; modelName: string; releaseNumber: number; recordId: number
  record: Record<string, unknown>; redactedFields: string[]
  fields: ModelCrudContract['fields']; relations: ModelCrudContract['relations']
  contract: ModelCrudContract
}
const runtimeRecordPage = ref<RuntimeRecordPage | null>(null)
const runtimeRecordPageLoading = ref(false)
const runtimeRecordError = ref('')
const runtimeRecordRelease = ref<number | null>(null)
const runtimeRecordEditorOpen = ref(false)
const runtimeRecordEditorGeneration = ref(0)
const runtimeRecordEditing = ref<Record<string, unknown> | null>(null)
const runtimeRecordExpectedVersion = ref<number | null>(null)
const runtimeRecordValues = ref<Record<string, unknown>>({})
const runtimeRecordSaving = ref(false)
const runtimeRecordDeleteBusy = ref<number | null>(null)
const runtimeCanDelete = computed(() => Boolean(modelCrudContract.value && hasPermission('data.' + modelCrudContract.value.modelCode + '.delete')))
const runtimeRecordPageNumber = ref(1)
const runtimeRecordSearch = ref('')
const runtimeRelationOptions = ref<Record<string, RuntimeRelationOptions>>({})
const runtimeRelationOptionsLoading = ref(false)
const runtimeRelationOptionsPendingRequests = ref(0)
const runtimeRelationOptionsErrors = ref<Record<string, string>>({})
const runtimeRelationOptionsRequestIds = ref<Record<string, number>>({})
const runtimeRelationSearch = ref<Record<string, string>>({})
const runtimeExpandedRelationRecordId = ref<number | null>(null)
const runtimeRelationDetails = ref<Record<string, RuntimeRelationRecord>>({})
const runtimeRelationDetailsLoading = ref(false)
const runtimeRelationDetailsGeneration = ref(0)
const runtimeRelationNavigator = ref<RuntimeRelationNavigatorNode[]>([])
const runtimeRelationNavigatorGeneration = ref(0)
const runtimeRelationNavigatorMaxDepth = 12
const runtimeRelationNavigatorLoading = ref(false)
const runtimeRelationNavigatorError = ref('')
const runtimeRelationNavigatorBusy = ref('')
const runtimeRelationEditor = ref<{
  modelId: number; releaseNumber: number; recordId: number; expectedVersion: number
  nodeKey: string; record: Record<string, unknown>; contract: ModelCrudContract
  values: Record<string, unknown>
  relationOptions: Record<string, RuntimeRelationOptions>
  relationSearch: Record<string, string>
  relationOptionsLoading: Record<string, boolean>
  relationOptionsErrors: Record<string, string>
  relationOptionsRequestIds: Record<string, number>
} | null>(null)
const runtimeRelationEditorLoading = ref(false)
const runtimeRelationEditorGeneration = ref(0)
const runtimeRelationEditorSaving = ref(false)
const runtimeRelationEditorConflict = ref(false)
const runtimeRelationEditorError = ref('')
const runtimeRelationEditorCanUpdate = computed(() => {
  const contract = runtimeRelationEditor.value?.contract
  const permission = contract?.operations.find(item => item.operation === 'UPDATE')?.requiredPermission
  return Boolean(permission && hasPermission(permission))
})
const runtimeRelationEditorFields = computed(() => {
  const editor = runtimeRelationEditor.value
  if (!editor) return []
  return editor.contract.fields.filter(field =>
    (field.readPermission === null || hasPermission(field.readPermission))
    && (field.writePermission === null || hasPermission(field.writePermission)))
})
const runtimeRecordOperation = (name: string) => modelCrudContract.value?.operations.find(item => item.operation === name)
const runtimeCan = (name: string) => {
  const permission = runtimeRecordOperation(name)?.requiredPermission
  return Boolean(permission && hasPermission(permission))
}
const runtimeFieldCanRead = (field: ModelCrudContract['fields'][number]) =>
  field.readPermission === null || hasPermission(field.readPermission)
const runtimeFieldCanWrite = (field: ModelCrudContract['fields'][number]) =>
  field.writePermission === null || hasPermission(field.writePermission)
const runtimeVisibleFields = computed(() => modelCrudContract.value?.fields.filter(runtimeFieldCanRead) ?? [])
const latestModelReleaseNumber = computed(() => modelReleases.value.reduce((latest, item) => Math.max(latest, item.releaseNumber), 0))

const fieldTypeOptions = [
  { value: 'STRING', label: '短文本' }, { value: 'TEXT', label: '长文本' },
  { value: 'INTEGER', label: '整数' }, { value: 'DECIMAL', label: '小数' },
  { value: 'BOOLEAN', label: '布尔值' }, { value: 'DATE', label: '日期' },
  { value: 'DATETIME', label: '日期时间' },
] as const

async function copyModelPreview() {
  if (!modelPreview.value) return
  try {
    await navigator.clipboard.writeText(modelPreview.value.sql)
    dataModelMessage.value = "SQL 已复制到剪贴板。"
  } catch {
    dataModelError.value = "复制失败，请手动选择 SQL 内容复制。"
  }
}

function resetModelDraft() {
  runtimeRecordEditorGeneration.value += 1
  runtimeRelationDetailsGeneration.value += 1
  runtimeExpandedRelationRecordId.value = null
  runtimeRelationDetails.value = {}
  runtimeRelationDetailsLoading.value = false
  runtimeRecordRelease.value = null
  runtimeRecordPage.value = null
  runtimeRecordEditorOpen.value = false
  runtimeRecordEditing.value = null
  runtimeRecordValues.value = {}
  modelMigrationPlan.value = null
  modelMigrationRecords.value = []
  modelMigrationApprovals.value = []
  modelMigrationPreflights.value = {}
  modelMigrationPreflightHistory.value = {}
  modelMigrationPreflightHistoryHasMore.value = {}
  modelMigrationTasks.value = []
  modelMigrationTaskManifestBindings.value = {}
  modelMigrationExecutionAttempts.value = {}
  modelMigrationExecutionAttemptsHasMore.value = {}
  modelPreview.value = null
  modelReleases.value = []
  modelReleaseDdlPlan.value = null
  modelReleaseDdlPlanLoading.value = null
  modelCrudContract.value = null
  modelCrudContractLoading.value = null
  modelCrudSourcePreview.value = null
  modelCrudSourcePreviewLoading.value = null
  modelOpenApiPreview.value = null
  modelOpenApiPreviewLoading.value = null
  modelDraftId.value = null
  modelDraftCode.value = ''
  modelDraftName.value = ''
  modelDraftDescription.value = ''
  modelDraftStatus.value = 'DRAFT'
  modelDraftVersion.value = 1
  modelDraftFields.value = []
  modelRelations.value = []
  modelRelationPreview.value = null
  modelRelationDrift.value = null
  dataModelMessage.value = ''
  dataModelError.value = ''
}
async function loadDataModels() {
  dataModelLoading.value = true
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<DataModelSummary[]>
    if (!response.ok || !body.success) throw new Error(body.message || '数据模型目录读取失败。')
    dataModels.value = body.data
    dataModelLoaded.value = true
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '数据模型目录暂时不可用。'
  } finally {
    dataModelLoading.value = false
  }
}
async function openRegisteredModelPage(item: NavigationItem) {
  runtimeRecordRelease.value = null
  runtimeRecordPage.value = null
  runtimeRecordEditorOpen.value = false
  runtimeRecordEditing.value = null
  modelCrudContract.value = null
  modelReleases.value = []
  if (item.modelId === null) {
    runtimeRecordError.value = '该业务数据页面缺少模型绑定，请联系菜单管理员修复注册项。'
    return
  }
  await openDataModel(item.modelId)
  if (modelDraftId.value !== item.modelId) {
    runtimeRecordError.value = dataModelError.value || '无法读取该页面绑定的数据模型。'
    return
  }
  const releaseNumber = latestModelReleaseNumber.value
  if (releaseNumber < 1) {
    runtimeRecordError.value = '该模型尚无可用发布版本，暂时不能打开业务数据页面。'
    return
  }
  await openRuntimeRecords(releaseNumber)
}
async function openDataModel(modelId: number) {
  runtimeRecordEditorGeneration.value += 1
  runtimeRelationDetailsGeneration.value += 1
  runtimeExpandedRelationRecordId.value = null
  runtimeRelationDetails.value = {}
  runtimeRelationDetailsLoading.value = false
  deletedModelRecords.value = null
  deletedModelRecordsPage.value = 1
  deletedModelRestoreBusy.value = null
  lifecycleHistoryRecordId.value = null
  lifecycleHistory.value = null
  lifecycleHistoryLoading.value = false
  deletedRetentionPreview.value = null
  deletedRetentionPreviewLoading.value = false
  retentionPolicy.value = null
  retentionPolicyLoading.value = false
  retentionPolicySaving.value = false
  retentionPolicyDecisionBusy.value = null
  retentionPolicyProposalReason.value = ''
  cleanupBatches.value = []
  cleanupBatchesLoading.value = false
  cleanupBatchCreating.value = false
  cleanupBatchDecisionBusy.value = null
  selectedCleanupBatch.value = null
  cleanupBatchDetailLoading.value = null
  cleanupPreflights.value = []
  cleanupPreflightsLoading.value = false
  cleanupPreflightBatchId.value = null
  cleanupPreflightBusy.value = null
  cleanupAuthorizations.value = []
  cleanupAuthorizationsLoading.value = false
  cleanupAuthorizationBusy.value = null
  cleanupTaskCreating.value = null
  cleanupTasks.value = []
  cleanupTasksLoading.value = false
  cleanupTaskDetail.value = null
  cleanupTaskDetailLoading.value = null
  cleanupTaskEventBusy.value = null
  modelMigrationTaskManifestBindings.value = {}
  modelReleaseDdlPlan.value = null
  modelReleaseDdlPlanLoading.value = null
  modelMigrationPlan.value = null
  modelPreview.value = null
  dataModelError.value = ''
  dataModelMessage.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId, {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<DataModelDetail>
    if (!response.ok || !body.success) throw new Error(body.message || '数据模型详情读取失败。')
    modelDraftId.value = body.data.model.id
    modelDraftCode.value = body.data.model.modelCode
    modelDraftName.value = body.data.model.modelName
    modelDraftDescription.value = body.data.model.description
    modelDraftStatus.value = body.data.model.status
    modelDraftVersion.value = body.data.model.version
    modelDraftFields.value = body.data.fields.map(field => ({ ...field }))
    await Promise.all([loadModelReleases(modelId), loadModelRelations(modelId)])
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '数据模型详情暂时不可用。'
  }
}
function addModelField() {
  if (modelDraftFields.value.length >= 100) {
    dataModelError.value = '单个模型最多支持100个字段。'
    return
  }
  modelDraftFields.value.push({
    fieldCode: '', fieldName: '', fieldType: 'STRING', required: false,
    uniqueValue: false, lengthLimit: 255, sortOrder: modelDraftFields.value.length,
    sensitive: false,
  })
}
function removeModelField(index: number) {
  const removed = modelDraftFields.value[index]
  modelDraftFields.value.splice(index, 1)
  modelDraftFields.value.forEach((field, order) => { field.sortOrder = order })
  if (removed) modelRelations.value = modelRelations.value.filter(relation => relation.sourceFieldCode !== removed.fieldCode)
}
function addModelRelation() {
  if (modelDraftStatus.value !== 'DRAFT' || modelDraftId.value === null) return
  const target = dataModels.value.find(model => model.id !== modelDraftId.value && model.status === 'DRAFT')
  modelRelations.value.push({
    relationCode: '', targetModelId: target?.id ?? 0,
    sourceFieldCode: modelDraftFields.value[0]?.fieldCode ?? '',
    targetFieldCode: 'id', onDelete: 'RESTRICT', onUpdate: 'NO ACTION',
    sortOrder: modelRelations.value.length,
  })
  modelRelationPreview.value = null
}
function removeModelRelation(index: number) {
  modelRelations.value.splice(index, 1)
  modelRelations.value.forEach((relation, order) => { relation.sortOrder = order })
}
async function loadModelRelations(modelId: number) {
  modelRelationsLoading.value = true
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId + '/relations', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<ModelRelation[]>
    if (!response.ok || !body.success) throw new Error(body.message || '模型关系读取失败。')
    if (modelDraftId.value === modelId) modelRelations.value = body.data
  } catch (cause) {
    if (modelDraftId.value === modelId) dataModelError.value = cause instanceof Error ? cause.message : '模型关系读取失败。'
  } finally {
    modelRelationsLoading.value = false
  }
}
async function saveModelRelations() {
  if (modelDraftId.value === null || modelDraftStatus.value !== 'DRAFT' || modelRelationsSaving.value) return
  if (!window.confirm('保存关系定义会递增模型草稿版本，并影响下一次发布快照。当前操作只保存元数据，不执行外键 DDL。继续吗？')) return
  const modelId = modelDraftId.value
  modelRelationsSaving.value = true
  dataModelError.value = ''
  dataModelMessage.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/developer/models/' + modelId + '/relations', {
      method: 'PUT', credentials: 'same-origin', headers,
      body: JSON.stringify({ expectedVersion: modelDraftVersion.value, relations: modelRelations.value }),
    })
    const body = await response.json() as ApiEnvelope<ModelRelation[]>
    if (!response.ok || !body.success) throw new Error(body.message || '模型关系保存失败。')
    modelRelations.value = body.data
    await openDataModel(modelId)
    modelRelationPreview.value = null
    modelRelationDrift.value = null
    dataModelMessage.value = '模型关系已保存，草稿版本已更新；尚未创建或修改任何物理外键。'
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '模型关系保存失败。'
  } finally {
    modelRelationsSaving.value = false
  }
}
async function previewModelRelations() {
  if (modelDraftId.value === null || modelRelationPreviewLoading.value) return
  modelRelationPreviewLoading.value = true
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + modelDraftId.value + '/relations/preview', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<RelationSqlPreview>
    if (!response.ok || !body.success) throw new Error(body.message || '关系 SQL 预览失败。')
    modelRelationPreview.value = body.data
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '关系 SQL 预览失败。'
  } finally {
    modelRelationPreviewLoading.value = false
  }
}
async function inspectModelRelationDrift() {
  if (modelDraftId.value === null || modelRelationDriftLoading.value) return
  modelRelationDriftLoading.value = true
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + modelDraftId.value + '/relations/schema-drift', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<RelationSchemaDrift>
    if (!response.ok || !body.success) throw new Error(body.message || '关系结构核验失败。')
    modelRelationDrift.value = body.data
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '关系结构核验失败。'
  } finally {
    modelRelationDriftLoading.value = false
  }
}
async function loadModelReleases(modelId: number) {
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId + '/releases', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<ModelRelease[]>
    if (!response.ok || !body.success) throw new Error(body.message || '模型发布历史读取失败。')
    modelReleases.value = body.data
    void loadRetentionPolicy()
  } catch (cause) {
    modelReleases.value = []
    dataModelError.value = cause instanceof Error ? cause.message : '模型发布历史暂时不可用。'
  }
}
async function loadDeletedModelRecords(page = 1) {
  if (modelDraftId.value === null || deletedModelRecordsLoading.value) return
  const modelId = modelDraftId.value
  deletedModelRecordsLoading.value = true
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId + '/records/deleted?page=' + page + '&pageSize=20', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<DeletedModelRecordPage>
    if (!response.ok || !body.success) throw new Error(body.message || '已删除记录读取失败。')
    if (modelDraftId.value !== modelId) return
    deletedModelRecords.value = body.data
    deletedModelRecordsPage.value = body.data.page
  } catch (cause) {
    deletedModelRecords.value = null
    dataModelError.value = cause instanceof Error ? cause.message : '已删除记录暂时不可用。'
  } finally {
    deletedModelRecordsLoading.value = false
  }
}
async function loadRetentionPolicy() {
  if (modelDraftId.value === null || retentionPolicyLoading.value) return
  const modelId = modelDraftId.value
  retentionPolicyLoading.value = true
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId + '/retention-policy', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<RetentionPolicyOverview>
    if (!response.ok || !body.success) throw new Error(body.message || '读取保留策略失败。')
    if (modelDraftId.value === modelId) retentionPolicy.value = body.data
    void loadCleanupBatches()
    void loadCleanupAuthorizations()
    void loadCleanupTasks()
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '读取保留策略失败。'
  } finally {
    retentionPolicyLoading.value = false
  }
}
async function loadCleanupBatches() {
  if (modelDraftId.value === null || cleanupBatchesLoading.value) return
  const modelId = modelDraftId.value
  cleanupBatchesLoading.value = true
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId + '/cleanup-batches', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    if (response.status === 403) {
      if (modelDraftId.value === modelId) cleanupBatches.value = []
      return
    }
    const body = await response.json() as ApiEnvelope<CleanupBatch[]>
    if (!response.ok || !body.success) throw new Error(body.message || '读取清理审批批次失败。')
    if (modelDraftId.value === modelId) cleanupBatches.value = body.data
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '读取清理审批批次失败。'
  } finally {
    cleanupBatchesLoading.value = false
  }
}
async function createCleanupBatch() {
  if (modelDraftId.value === null || cleanupBatchCreating.value) return
  const modelId = modelDraftId.value
  cleanupBatchCreating.value = true
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId + '/cleanup-batches/current', {
      method: 'POST', credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<CleanupBatch>
    if (!response.ok || !body.success) throw new Error(body.message || '创建清理审批批次失败。')
    selectedCleanupBatch.value = body.data
    await loadCleanupBatches()
    await loadCleanupBatch(body.data.id)
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '创建清理审批批次失败。'
  } finally {
    cleanupBatchCreating.value = false
  }
}
async function loadCleanupBatch(batchId: number) {
  if (modelDraftId.value === null || cleanupBatchDetailLoading.value !== null) return
  const modelId = modelDraftId.value
  cleanupPreflights.value = []
  cleanupPreflightBatchId.value = batchId
  cleanupBatchDetailLoading.value = batchId
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId + '/cleanup-batches/' + batchId, {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<CleanupBatch>
    if (!response.ok || !body.success) throw new Error(body.message || '读取清理批次详情失败。')
    if (modelDraftId.value === modelId) selectedCleanupBatch.value = body.data
    if (modelDraftId.value === modelId) await loadCleanupPreflights(batchId)
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '读取清理批次详情失败。'
  } finally {
    cleanupBatchDetailLoading.value = null
  }
}
async function loadCleanupPreflights(batchId: number) {
  if (modelDraftId.value === null) return
  const modelId = modelDraftId.value
  cleanupPreflightBatchId.value = batchId
  cleanupPreflightsLoading.value = true
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId
      + '/cleanup-batches/' + batchId + '/preflights', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<CleanupPreflight[]>
    if (!response.ok || !body.success) throw new Error(body.message || '读取清理前复核历史失败。')
    if (modelDraftId.value === modelId && cleanupPreflightBatchId.value === batchId
      && selectedCleanupBatch.value?.id === batchId) cleanupPreflights.value = body.data
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '读取清理前复核历史失败。'
  } finally {
    cleanupPreflightsLoading.value = false
  }
}
async function preflightCleanupBatch(batchId: number) {
  if (modelDraftId.value === null || cleanupPreflightBusy.value !== null) return
  const modelId = modelDraftId.value
  cleanupPreflightBusy.value = batchId
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId
      + '/cleanup-batches/' + batchId + '/preflight', {
      method: 'POST', credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<CleanupPreflight>
    if (!response.ok || !body.success) throw new Error(body.message || '清理前复核失败。')
    if (modelDraftId.value === modelId && cleanupPreflightBatchId.value === batchId
      && selectedCleanupBatch.value?.id === batchId) {
      cleanupPreflights.value = [body.data, ...cleanupPreflights.value.filter(item => item.id !== body.data.id)]
    }
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '清理前复核失败。'
    await loadCleanupPreflights(batchId)
  } finally {
    cleanupPreflightBusy.value = null
  }
}
async function decideCleanupBatch(batchId: number, decision: 'approve' | 'reject') {
  if (cleanupBatchDecisionBusy.value !== null) return
  cleanupBatchDecisionBusy.value = batchId
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/cleanup-batches/' + batchId + '/' + decision, {
      method: 'POST', credentials: 'same-origin',
      headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
      body: JSON.stringify({ note: '' }),
    })
    const body = await response.json() as ApiEnvelope<unknown>
    if (!response.ok || !body.success) throw new Error(body.message || '清理批次审批失败。')
    await loadCleanupBatches()
    await loadCleanupBatch(batchId)
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '清理批次审批失败。'
    await loadCleanupBatches()
  } finally {
    cleanupBatchDecisionBusy.value = null
  }
}
async function loadCleanupAuthorizations() {
  if (modelDraftId.value === null || cleanupAuthorizationsLoading.value) return
  const modelId = modelDraftId.value
  cleanupAuthorizationsLoading.value = true
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId + '/cleanup-execution-authorizations', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    if (response.status === 403) {
      if (modelDraftId.value === modelId) cleanupAuthorizations.value = []
      return
    }
    const body = await response.json() as ApiEnvelope<CleanupExecutionAuthorization[]>
    if (!response.ok || !body.success) throw new Error(body.message || '读取清理执行授权失败。')
    if (modelDraftId.value === modelId) cleanupAuthorizations.value = body.data
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '读取清理执行授权失败。'
  } finally {
    cleanupAuthorizationsLoading.value = false
  }
}
async function authorizeCleanupBatch(batchId: number) {
  if (modelDraftId.value === null || cleanupAuthorizationBusy.value !== null) return
  const modelId = modelDraftId.value
  cleanupAuthorizationBusy.value = batchId
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId
      + '/cleanup-batches/' + batchId + '/execution-authorization', {
      method: 'POST', credentials: 'same-origin',
      headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
      body: JSON.stringify({ note: '独立执行授权；物理删除保持关闭，仅用于创建准备任务。' }),
    })
    const body = await response.json() as ApiEnvelope<unknown>
    if (!response.ok || !body.success) throw new Error(body.message || '独立执行授权失败。')
    await loadCleanupAuthorizations()
    dataModelMessage.value = '独立授权已记录。请由另一位有权限的操作者创建准备任务。'
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '独立执行授权失败。'
  } finally {
    cleanupAuthorizationBusy.value = null
  }
}
async function loadCleanupTasks() {
  if (modelDraftId.value === null || cleanupTasksLoading.value) return
  const modelId = modelDraftId.value
  cleanupTasksLoading.value = true
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId + '/cleanup-tasks', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    if (response.status === 403) {
      if (modelDraftId.value === modelId) cleanupTasks.value = []
      return
    }
    const body = await response.json() as ApiEnvelope<CleanupTaskSummary[]>
    if (!response.ok || !body.success) throw new Error(body.message || '读取清理准备任务失败。')
    if (modelDraftId.value === modelId) cleanupTasks.value = body.data
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '读取清理准备任务失败。'
  } finally {
    cleanupTasksLoading.value = false
  }
}
async function createCleanupTask(executionAuthorizationId: number) {
  if (modelDraftId.value === null || cleanupTaskCreating.value !== null) return
  const modelId = modelDraftId.value
  cleanupTaskCreating.value = executionAuthorizationId
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId + '/cleanup-tasks', {
      method: 'POST', credentials: 'same-origin',
      headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
      body: JSON.stringify({ executionAuthorizationId, note: '依据独立授权创建非破坏性清理准备任务。' }),
    })
    const body = await response.json() as ApiEnvelope<CleanupTaskDetail>
    if (!response.ok || !body.success) throw new Error(body.message || '创建清理准备任务失败。')
    if (modelDraftId.value === modelId) cleanupTaskDetail.value = body.data
    await Promise.all([loadCleanupAuthorizations(), loadCleanupTasks()])
    dataModelMessage.value = '准备任务已创建；尚未执行任何物理删除。'
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '创建清理准备任务失败。'
  } finally {
    cleanupTaskCreating.value = null
  }
}
async function loadCleanupTask(taskId: number) {
  if (modelDraftId.value === null || cleanupTaskDetailLoading.value !== null) return
  const modelId = modelDraftId.value
  cleanupTaskDetailLoading.value = taskId
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId + '/cleanup-tasks/' + taskId, {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<CleanupTaskDetail>
    if (!response.ok || !body.success) throw new Error(body.message || '读取清理任务详情失败。')
    if (modelDraftId.value === modelId) cleanupTaskDetail.value = body.data
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '读取清理任务详情失败。'
  } finally {
    cleanupTaskDetailLoading.value = null
  }
}
async function appendCleanupTaskEvent(task: CleanupTaskDetail, toStatus: CleanupTaskDetail['currentStatus']) {
  if (modelDraftId.value === null || cleanupTaskEventBusy.value !== null) return
  const modelId = modelDraftId.value
  cleanupTaskEventBusy.value = task.id
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId + '/cleanup-tasks/' + task.id + '/events', {
      method: 'POST', credentials: 'same-origin',
      headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
      body: JSON.stringify({
        expectedFromStatus: task.currentStatus, toStatus,
        note: '准备任务状态变更：' + task.currentStatus + ' -> ' + toStatus,
      }),
    })
    const body = await response.json() as ApiEnvelope<CleanupTaskDetail>
    if (!response.ok || !body.success) throw new Error(body.message || '清理任务状态更新失败。')
    if (modelDraftId.value === modelId) cleanupTaskDetail.value = body.data
    await loadCleanupTasks()
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '清理任务状态更新失败。'
    await loadCleanupTask(task.id)
  } finally {
    cleanupTaskEventBusy.value = null
  }
}
async function proposeRetentionPolicy() {
  if (modelDraftId.value === null || retentionPolicySaving.value) return
  const reason = retentionPolicyProposalReason.value.trim()
  if (!reason) { dataModelError.value = '请填写策略变更原因。'; return }
  const modelId = modelDraftId.value
  retentionPolicySaving.value = true
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId + '/retention-policy', {
      method: 'POST', credentials: 'same-origin',
      headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
      body: JSON.stringify({ minimumAgeDays: retentionPolicyProposalAgeDays.value, reason }),
    })
    const body = await response.json() as ApiEnvelope<unknown>
    if (!response.ok || !body.success) throw new Error(body.message || '提交保留策略提案失败。')
    retentionPolicyProposalReason.value = ''
    await loadRetentionPolicy()
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '提交保留策略提案失败。'
  } finally {
    retentionPolicySaving.value = false
  }
}
async function decideRetentionPolicy(policyVersionId: number, decision: 'approve' | 'reject') {
  if (retentionPolicyDecisionBusy.value !== null) return
  retentionPolicyDecisionBusy.value = policyVersionId
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/retention-policy-versions/'
      + policyVersionId + '/' + decision, {
      method: 'POST', credentials: 'same-origin',
      headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
      body: JSON.stringify({ note: '' }),
    })
    const body = await response.json() as ApiEnvelope<unknown>
    if (!response.ok || !body.success) throw new Error(body.message || '保留策略审批失败。')
    await loadRetentionPolicy()
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '保留策略审批失败。'
  } finally {
    retentionPolicyDecisionBusy.value = null
  }
}
async function previewDeletedRecordRetention(page = 1) {
  if (modelDraftId.value === null || deletedRetentionPreviewLoading.value) return
  const modelId = modelDraftId.value
  const minimumAgeDays = deletedRetentionMinimumAgeDays.value
  deletedRetentionPreviewLoading.value = true
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId
      + '/records/deleted/retention-preview?minimumAgeDays=' + minimumAgeDays
      + '&page=' + page + '&pageSize=20', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<DeletedRetentionPreview>
    if (!response.ok || !body.success) throw new Error(body.message || '保留期限预览失败。')
    if (modelDraftId.value !== modelId) return
    deletedRetentionPreview.value = body.data
  } catch (cause) {
    deletedRetentionPreview.value = null
    dataModelError.value = cause instanceof Error ? cause.message : '保留期限预览暂时不可用。'
  } finally {
    deletedRetentionPreviewLoading.value = false
  }
}
async function previewDeletedRecordRetentionUsingPolicy(page = 1) {
  if (modelDraftId.value === null || deletedRetentionPreviewLoading.value) return
  const modelId = modelDraftId.value
  deletedRetentionPreviewLoading.value = true
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId
      + '/records/deleted/retention-preview/current?page=' + page + '&pageSize=20', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<DeletedRetentionPreview>
    if (!response.ok || !body.success) throw new Error(body.message || '按已批准策略预览失败。')
    if (modelDraftId.value === modelId) deletedRetentionPreview.value = body.data
  } catch (cause) {
    deletedRetentionPreview.value = null
    dataModelError.value = cause instanceof Error ? cause.message : '按已批准策略预览失败。'
  } finally {
    deletedRetentionPreviewLoading.value = false
  }
}
async function loadRecordLifecycleHistory(recordId: number, page = 1) {
  if (modelDraftId.value === null || lifecycleHistoryLoading.value) return
  const modelId = modelDraftId.value
  if (lifecycleHistoryRecordId.value === recordId && lifecycleHistory.value?.page === page) {
    lifecycleHistoryRecordId.value = null
    lifecycleHistory.value = null
    return
  }
  lifecycleHistoryRecordId.value = recordId
  lifecycleHistoryLoading.value = true
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId + '/records/' + recordId
      + '/lifecycle-history?page=' + page + '&pageSize=10', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<RecordLifecycleHistoryPage>
    if (!response.ok || !body.success) throw new Error(body.message || '记录生命周期历史读取失败。')
    if (modelDraftId.value !== modelId || lifecycleHistoryRecordId.value !== recordId) return
    lifecycleHistory.value = body.data
  } catch (cause) {
    lifecycleHistory.value = null
    dataModelError.value = cause instanceof Error ? cause.message : '记录生命周期历史暂时不可用。'
  } finally {
    lifecycleHistoryLoading.value = false
  }
}
async function restoreDeletedModelRecord(record: DeletedModelRecord) {
  if (modelDraftId.value === null || deletedModelRestoreBusy.value !== null) return
  if (!window.confirm(`确定恢复记录 #${record.recordId} 吗？恢复后该记录将重新出现在正常列表和关联查询中。`)) return
  const modelId = modelDraftId.value
  deletedModelRestoreBusy.value = record.recordId
  dataModelError.value = ''
  dataModelMessage.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/developer/models/' + modelId + '/records/' + record.recordId
      + '/restore?expectedVersion=' + record.recordVersion, {
      method: 'POST', credentials: 'same-origin', headers, body: '{}',
    })
    const body = await response.json() as ApiEnvelope<{ recordId: number; version: number; state: string }>
    if (!response.ok || !body.success) throw new Error(body.message || '记录恢复失败。')
    dataModelMessage.value = `记录 #${record.recordId} 已恢复，当前版本 v${body.data.version}。`
    await loadDeletedModelRecords(deletedModelRecordsPage.value)
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '记录恢复失败，请稍后重试。'
  } finally {
    deletedModelRestoreBusy.value = null
  }
}
async function openRuntimeRecords(releaseNumber: number) {
  if (modelDraftId.value === null || runtimeRecordPageLoading.value) return
  const modelId = modelDraftId.value
  runtimeRecordError.value = ''
  runtimeRecordSearch.value = ''
  closeRuntimeRelationNavigator()
  if (releaseNumber !== latestModelReleaseNumber.value) {
    runtimeRecordError.value = '业务记录工作台只对当前最新发布版本开放，历史版本仅用于契约和源码审查。'
    return
  }
  runtimeRecordPageLoading.value = true
  runtimeRecordRelease.value = releaseNumber
  runtimeRecordPage.value = null
  try {
    const contractResponse = await fetch('/api/v1/developer/models/' + modelId + '/releases/' + releaseNumber + '/crud-contract', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const contractBody = await contractResponse.json() as ApiEnvelope<ModelCrudContract>
    if (!contractResponse.ok || !contractBody.success) throw new Error(contractBody.message || '读取 CRUD 权限契约失败。')
    if (modelDraftId.value !== modelId) return
    modelCrudContract.value = contractBody.data
    runtimeRelationOptions.value = {}
    runtimeRelationDetails.value = {}
    runtimeExpandedRelationRecordId.value = null
    await loadRuntimeRelationOptions(modelId)
    if (!contractBody.data.operations.some(item => item.operation === 'LIST' && hasPermission(item.requiredPermission))) {
      throw new Error('当前账号没有该模型的列表读取权限。')
    }
    await loadRuntimeRecordPage(1, modelId, releaseNumber)
  } catch (cause) {
    runtimeRecordError.value = cause instanceof Error ? cause.message : '业务记录暂时不可用。'
  } finally {
    runtimeRecordPageLoading.value = false
  }
}
async function loadRuntimeRelationOptions(
  modelId = modelDraftId.value, relationCode?: string, query = '', page = 1,
) {
  if (modelId === null || !modelCrudContract.value?.relations.length) return
  const relations = modelCrudContract.value.relations.filter(relation => !relationCode || relation.relationCode === relationCode)
  if (!relations.length) return

  // Each relation owns a monotonically increasing request token. A slower previous
  // search/page response must never replace the result of a newer user action.
  const requestIds = { ...runtimeRelationOptionsRequestIds.value }
  const requestTokens: Record<string, number> = {}
  relations.forEach(relation => {
    const code = relation.relationCode
    requestTokens[code] = (requestIds[code] ?? 0) + 1
    requestIds[code] = requestTokens[code]
  })
  runtimeRelationOptionsRequestIds.value = requestIds
  // A fresh search/page-one request invalidates previously visible choices immediately.
  // Never keep a cached selected option as a fallback after target access may have changed.
  if (page === 1) {
    const cleared = { ...runtimeRelationOptions.value }
    relations.forEach(relation => { delete cleared[relation.relationCode] })
    runtimeRelationOptions.value = cleared
  }

  runtimeRelationOptionsPendingRequests.value += 1
  runtimeRelationOptionsLoading.value = true
  try {
    const results = await Promise.allSettled(relations.map(async relation => {
      const params = new URLSearchParams({ q: query.trim(), page: String(page), pageSize: '50' })
      const response = await fetch('/api/v1/developer/models/' + modelId + '/records/relations/' + encodeURIComponent(relation.relationCode) + '/options?' + params.toString(), {
        credentials: 'same-origin', headers: { Accept: 'application/json' },
      })
      const body = await response.json() as ApiEnvelope<RuntimeRelationOptions>
      if (!response.ok || !body.success) throw new Error(body.message || '关联选项读取失败。')
      return [relation.relationCode, body.data] as const
    }))

    if (modelDraftId.value !== modelId) return
    const loaded: Record<string, RuntimeRelationOptions> = {}
    const errors = { ...runtimeRelationOptionsErrors.value }
    results.forEach((result, index) => {
      const code = relations[index].relationCode
      if (runtimeRelationOptionsRequestIds.value[code] !== requestTokens[code]) return
      if (result.status === 'fulfilled') {
        const incoming = result.value[1]
        const previous = runtimeRelationOptions.value[code]
        const mergedOptions = page > 1 && previous
          ? [...previous.options, ...incoming.options.filter(option =>
              !previous.options.some(existing => String(existing.value) === String(option.value)))]
          : incoming.options
        loaded[code] = { ...incoming, options: mergedOptions }
        delete errors[code]
      } else {
        errors[code] = result.reason instanceof Error ? result.reason.message : '关联选项读取失败。'
      }
    })
    runtimeRelationOptions.value = { ...runtimeRelationOptions.value, ...loaded }
    runtimeRelationOptionsErrors.value = errors
  } finally {
    runtimeRelationOptionsPendingRequests.value = Math.max(0, runtimeRelationOptionsPendingRequests.value - 1)
    runtimeRelationOptionsLoading.value = runtimeRelationOptionsPendingRequests.value > 0
  }
}
function searchRuntimeRelationOptions(relationCode: string) {
  if (modelDraftId.value === null) return
  void loadRuntimeRelationOptions(modelDraftId.value, relationCode, runtimeRelationSearch.value[relationCode] ?? '', 1)
}
function loadMoreRuntimeRelationOptions(relationCode: string) {
  if (modelDraftId.value === null) return
  const current = runtimeRelationOptions.value[relationCode]
  if (!current || current.page * current.pageSize >= current.total) return
  void loadRuntimeRelationOptions(modelDraftId.value, relationCode, runtimeRelationSearch.value[relationCode] ?? '', current.page + 1)
}
async function toggleRuntimeRecordRelations(record: Record<string, unknown>) {
  const recordId = Number(record.id)
  if (!Number.isSafeInteger(recordId) || recordId < 1 || modelDraftId.value === null) return
  if (runtimeExpandedRelationRecordId.value === recordId) {
    runtimeRelationDetailsGeneration.value += 1
    runtimeExpandedRelationRecordId.value = null
    runtimeRelationDetailsLoading.value = false
    return
  }
  const modelId = modelDraftId.value
  const generation = ++runtimeRelationDetailsGeneration.value
  runtimeExpandedRelationRecordId.value = recordId
  runtimeRelationDetailsLoading.value = true
  // Drop the previous snapshot before revalidating visibility and target state.
  const detailPrefix = recordId + ':'
  runtimeRelationDetails.value = Object.fromEntries(
    Object.entries(runtimeRelationDetails.value).filter(([key]) => !key.startsWith(detailPrefix)))
  const relations = modelCrudContract.value?.relations ?? []
  try {
    const results = await Promise.allSettled(relations.map(async relation => {
      const response = await fetch('/api/v1/developer/models/' + modelId + '/records/' + recordId + '/relations/' + encodeURIComponent(relation.relationCode), {
        credentials: 'same-origin', headers: { Accept: 'application/json' },
      })
      const body = await response.json() as ApiEnvelope<RuntimeRelationRecord>
      if (!response.ok || !body.success) throw new Error(body.message || '关联记录读取失败。')
      return [relation.relationCode, body.data] as const
    }))
    if (generation !== runtimeRelationDetailsGeneration.value
        || modelDraftId.value !== modelId || runtimeExpandedRelationRecordId.value !== recordId) return
    const loaded: Record<string, RuntimeRelationRecord> = {}
    results.forEach((result, index) => {
      if (result.status === 'fulfilled') loaded[result.value[0]] = result.value[1]
      else loaded[relations[index].relationCode] = {
        relationCode: relations[index].relationCode, targetModelId: relations[index].targetModelId,
        targetRecord: { _error: result.reason instanceof Error ? result.reason.message : '关联记录读取失败。' }, redactedFields: [],
      }
    })
    runtimeRelationDetails.value = { ...runtimeRelationDetails.value, ...Object.fromEntries(
      Object.entries(loaded).map(([code, detail]) => [recordId + ':' + code, detail])) }
  } finally {
    if (generation === runtimeRelationDetailsGeneration.value
        && modelDraftId.value === modelId && runtimeExpandedRelationRecordId.value === recordId) {
      runtimeRelationDetailsLoading.value = false
    }
  }
}
async function loadRuntimeRelationNavigatorNode(modelId: number, record: Record<string, unknown>, modelNameFallback: string, redactedFields: string[] = []) {
  const recordId = Number(record.id)
  if (!Number.isSafeInteger(recordId) || recordId < 1) throw new Error('关联记录缺少有效记录编号，无法继续导航。')
  const currentPath = runtimeRelationNavigator.value
  if (currentPath.length >= runtimeRelationNavigatorMaxDepth) {
    throw new Error('关联导航已达到最大深度（' + runtimeRelationNavigatorMaxDepth + ' 层），请返回上层后继续。')
  }
  if (currentPath.some(node => node.modelId === modelId && node.recordId === recordId)) {
    throw new Error('检测到循环关联：该模型记录已在当前导航路径中，已阻止重复展开。')
  }
  const generation = runtimeRelationNavigatorGeneration.value
  const expectedPath = currentPath.map(node => node.modelId + ':' + node.recordId)
  const releasesResponse = await fetch('/api/v1/developer/models/' + modelId + '/releases', {
    credentials: 'same-origin', headers: { Accept: 'application/json' },
  })
  const releasesBody = await releasesResponse.json() as ApiEnvelope<{ releaseNumber: number; integrityVerified: boolean }[]>
  if (!releasesResponse.ok || !releasesBody.success) throw new Error(releasesBody.message || '关联模型发布版本读取失败。')
  const release = releasesBody.data.filter(item => item.integrityVerified)
    .sort((left, right) => right.releaseNumber - left.releaseNumber)[0]
  if (!release) throw new Error('关联模型没有可验证的发布版本，已停止继续导航。')
  const contractResponse = await fetch('/api/v1/developer/models/' + modelId + '/releases/' + release.releaseNumber + '/crud-contract', {
    credentials: 'same-origin', headers: { Accept: 'application/json' },
  })
  const contractBody = await contractResponse.json() as ApiEnvelope<ModelCrudContract>
  if (!contractResponse.ok || !contractBody.success) throw new Error(contractBody.message || '关联模型 CRUD 契约读取失败。')

  // The relation-detail response is only a navigation hint. Re-read the target record
  // under the current READ permission and data scope before putting it in the path;
  // the target may have been deleted, changed, or become invisible since expansion.
  const recordResponse = await fetch('/api/v1/developer/models/' + modelId + '/records/' + recordId, {
    credentials: 'same-origin', headers: { Accept: 'application/json' },
  })
  const recordBody = await recordResponse.json() as ApiEnvelope<Record<string, unknown>>
  if (!recordResponse.ok || !recordBody.success) {
    throw new Error(recordBody.message || '关联记录已不可见或已失效，已停止继续导航。')
  }
  const latestPath = runtimeRelationNavigator.value.map(node => node.modelId + ':' + node.recordId)
  if (generation !== runtimeRelationNavigatorGeneration.value
      || latestPath.length !== expectedPath.length
      || latestPath.some((key, index) => key !== expectedPath[index])) return
  runtimeRelationNavigator.value = [...runtimeRelationNavigator.value, {
    modelId, modelName: contractBody.data.modelName || modelNameFallback,
    releaseNumber: release.releaseNumber, recordId, record: recordBody.data, redactedFields,
    fields: contractBody.data.fields.filter(field =>
      field.readPermission === null || hasPermission(field.readPermission) || redactedFields.includes(field.fieldCode)),
    relations: contractBody.data.relations, contract: contractBody.data,
  }]
}
async function openRuntimeRelatedRecord(detail: RuntimeRelationRecord) {
  if (!detail.targetRecord || runtimeRelationNavigatorLoading.value || runtimeRelationEditorSaving.value) return
  if (runtimeRelationEditor.value && !confirmDiscardRuntimeRelationEditorChanges()) return
  if (runtimeRelationEditor.value || runtimeRelationEditorLoading.value) {
    runtimeRelationEditorGeneration.value += 1
    runtimeRelationEditor.value = null
    runtimeRelationEditorLoading.value = false
    runtimeRelationEditorError.value = ''
  }
  runtimeRelationNavigatorGeneration.value += 1
  const generation = runtimeRelationNavigatorGeneration.value
  runtimeRelationNavigator.value = []
  runtimeRelationNavigatorError.value = ''
  runtimeRelationNavigatorLoading.value = true
  try {
    await loadRuntimeRelationNavigatorNode(detail.targetModelId, detail.targetRecord, '关联模型 #' + detail.targetModelId, detail.redactedFields)
  } catch (cause) {
    if (generation === runtimeRelationNavigatorGeneration.value) {
      runtimeRelationNavigatorError.value = cause instanceof Error ? cause.message : '关联记录导航失败。'
    }
  } finally {
    if (generation === runtimeRelationNavigatorGeneration.value) runtimeRelationNavigatorLoading.value = false
  }
}
function runtimeRelationEditorHasUnsavedChanges() {
  const editor = runtimeRelationEditor.value
  if (!editor) return false
  return runtimeRelationEditorFields.value.some(field =>
    Object.prototype.hasOwnProperty.call(editor.values, field.fieldCode)
    && String(editor.values[field.fieldCode] ?? '') !== String(editor.record[field.fieldCode] ?? ''))
}
function confirmDiscardRuntimeRelationEditorChanges() {
  return !runtimeRelationEditorHasUnsavedChanges()
    || window.confirm('关联记录编辑内容尚未保存。继续操作将丢弃当前草稿，是否继续？')
}
async function openRuntimeNestedRelation(node: RuntimeRelationNavigatorNode, relation: ModelCrudContract['relations'][number]) {
  const key = node.recordId + ':' + relation.relationCode
  if (runtimeRelationNavigatorBusy.value || runtimeRelationEditorSaving.value) return
  if (runtimeRelationEditor.value && !confirmDiscardRuntimeRelationEditorChanges()) return
  if (runtimeRelationEditor.value || runtimeRelationEditorLoading.value) {
    runtimeRelationEditorGeneration.value += 1
    runtimeRelationEditor.value = null
    runtimeRelationEditorLoading.value = false
    runtimeRelationEditorError.value = ''
  }
  if (runtimeRelationNavigator.value.length >= runtimeRelationNavigatorMaxDepth) {
    runtimeRelationNavigatorError.value = '关联导航已达到最大深度（' + runtimeRelationNavigatorMaxDepth + ' 层），请返回上层后继续。'
    return
  }
  const generation = runtimeRelationNavigatorGeneration.value
  const expectedPath = runtimeRelationNavigator.value.map(item => item.modelId + ':' + item.recordId)
  const isCurrentNavigation = () => generation === runtimeRelationNavigatorGeneration.value
    && expectedPath.length === runtimeRelationNavigator.value.length
    && expectedPath.every((item, index) =>
      item === runtimeRelationNavigator.value[index].modelId + ':' + runtimeRelationNavigator.value[index].recordId)
  runtimeRelationNavigatorBusy.value = key
  runtimeRelationNavigatorError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + node.modelId + '/records/' + node.recordId + '/relations/' + encodeURIComponent(relation.relationCode), {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<RuntimeRelationRecord>
    if (!isCurrentNavigation()) return
    if (!response.ok || !body.success) throw new Error(body.message || '下一层关联记录读取失败。')
    if (!body.data.targetRecord) throw new Error('该字段当前没有关联记录。')
    const targetRecordId = Number(body.data.targetRecord.id)
    if (runtimeRelationNavigator.value.some(item => item.modelId === body.data.targetModelId && item.recordId === targetRecordId)) {
      throw new Error('检测到循环关联：该模型记录已在当前导航路径中，已阻止重复展开。')
    }
    await loadRuntimeRelationNavigatorNode(body.data.targetModelId, body.data.targetRecord, '关联模型 #' + body.data.targetModelId, body.data.redactedFields)
  } catch (cause) {
    if (isCurrentNavigation()) {
      runtimeRelationNavigatorError.value = cause instanceof Error ? cause.message : '下一层关联记录读取失败。'
    }
  } finally {
    if (runtimeRelationNavigatorBusy.value === key && isCurrentNavigation()) {
      runtimeRelationNavigatorBusy.value = ''
    }
  }
}
function navigateRuntimeRelationAncestor(index: number) {
  if (runtimeRelationEditorSaving.value || !Number.isInteger(index)
      || index < 0 || index >= runtimeRelationNavigator.value.length) return
  if (runtimeRelationEditor.value && !confirmDiscardRuntimeRelationEditorChanges()) return
  runtimeRelationEditorGeneration.value += 1
  runtimeRelationEditor.value = null
  runtimeRelationEditorLoading.value = false
  runtimeRelationEditorError.value = ''
  runtimeRelationNavigatorGeneration.value += 1
  runtimeRelationNavigator.value = runtimeRelationNavigator.value.slice(0, index + 1)
  runtimeRelationNavigatorError.value = ''
  runtimeRelationNavigatorBusy.value = ''
}
async function openRuntimeRelationRecordEditor(node: RuntimeRelationNavigatorNode) {
  if (runtimeRelationEditorLoading.value || runtimeRelationEditorSaving.value) return
  const generation = ++runtimeRelationEditorGeneration.value
  const updatePermission = node.contract.operations.find(item => item.operation === 'UPDATE')?.requiredPermission
  const readPermission = node.contract.operations.find(item => item.operation === 'READ')?.requiredPermission
  if (!updatePermission || !hasPermission(updatePermission) || !readPermission || !hasPermission(readPermission)) {
    runtimeRelationNavigatorError.value = '当前账号没有该关联模型记录的读取或更新权限。'
    return
  }
  runtimeRelationEditorLoading.value = true
  runtimeRelationEditorConflict.value = false
  runtimeRelationEditorError.value = ''
  runtimeRelationEditor.value = null
  const nodeKey = node.modelId + ':' + node.recordId
  try {
    const response = await fetch('/api/v1/developer/models/' + node.modelId + '/records/' + node.recordId, {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<Record<string, unknown>>
    if (!response.ok || !body.success) throw new Error(body.message || '关联记录详情读取失败。')
    if (generation !== runtimeRelationEditorGeneration.value) return
    const expectedVersion = Number(body.data.version)
    if (!Number.isSafeInteger(expectedVersion) || expectedVersion < 1) {
      throw new Error('关联记录缺少有效版本号，已停止编辑。')
    }
    const serverRecord = body.data as Record<string, unknown> & { version: number }
    const writableFields = node.contract.fields.filter(field =>
      (field.readPermission === null || hasPermission(field.readPermission))
      && (field.writePermission === null || hasPermission(field.writePermission)))
    const values = Object.fromEntries(writableFields.map(field => [
      field.fieldCode, serverRecord[field.fieldCode] ?? '',
    ]))
    runtimeRelationEditor.value = {
      modelId: node.modelId, releaseNumber: node.releaseNumber, recordId: node.recordId,
      expectedVersion, nodeKey, record: serverRecord, contract: node.contract, values,
      relationOptions: {}, relationSearch: {}, relationOptionsLoading: {},
      relationOptionsErrors: {}, relationOptionsRequestIds: {},
    }
    await Promise.all(node.contract.relations.filter(relation => {
      const field = node.contract.fields.find(item => item.fieldCode === relation.sourceFieldCode)
      return Boolean(field && (field.readPermission === null || hasPermission(field.readPermission))
        && (field.writePermission === null || hasPermission(field.writePermission)))
    }).map(relation => loadRuntimeRelationEditorOptions(relation.relationCode)))
  } catch (cause) {
    if (generation === runtimeRelationEditorGeneration.value) {
      runtimeRelationEditorError.value = cause instanceof Error ? cause.message : '关联记录详情读取失败。'
    }
  } finally {
    if (generation === runtimeRelationEditorGeneration.value) runtimeRelationEditorLoading.value = false
  }
}
function setRuntimeRelationEditorValue(fieldCode: string, value: unknown) {
  if (!runtimeRelationEditor.value) return
  runtimeRelationEditor.value = {
    ...runtimeRelationEditor.value,
    values: { ...runtimeRelationEditor.value.values, [fieldCode]: value },
  }
}
function runtimeRelationEditorRelation(fieldCode: string) {
  return runtimeRelationEditor.value?.contract.relations.find(relation => relation.sourceFieldCode === fieldCode) ?? null
}
async function loadRuntimeRelationEditorOptions(relationCode: string, query = '', page = 1) {
  const editor = runtimeRelationEditor.value
  if (!editor) return
  const relation = editor.contract.relations.find(item => item.relationCode === relationCode)
  if (!relation) return
  const requestId = (editor.relationOptionsRequestIds[relationCode] ?? 0) + 1
  const generation = runtimeRelationEditorGeneration.value
  runtimeRelationEditor.value = {
    ...editor,
    relationOptionsLoading: { ...editor.relationOptionsLoading, [relationCode]: true },
    relationOptionsErrors: { ...editor.relationOptionsErrors, [relationCode]: '' },
    relationOptionsRequestIds: { ...editor.relationOptionsRequestIds, [relationCode]: requestId },
    relationSearch: { ...editor.relationSearch, [relationCode]: query },
    relationOptions: page === 1
      ? Object.fromEntries(Object.entries(editor.relationOptions).filter(([code]) => code !== relationCode))
      : editor.relationOptions,
  }
  try {
    const params = new URLSearchParams({ q: query, page: String(page), pageSize: '50' })
    const response = await fetch('/api/v1/developer/models/' + editor.modelId + '/records/relations/'
      + encodeURIComponent(relationCode) + '/options?' + params.toString(), {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<RuntimeRelationOptions>
    if (!response.ok || !body.success) throw new Error(body.message || '关联选项读取失败。')
    const latest = runtimeRelationEditor.value
    if (generation !== runtimeRelationEditorGeneration.value || !latest
        || latest.relationOptionsRequestIds[relationCode] !== requestId) return
    const previous = latest.relationOptions[relationCode]
    const incoming = body.data
    const merged = page > 1 && previous
      ? [...previous.options, ...incoming.options.filter(option =>
          !previous.options.some(existing => String(existing.value) === String(option.value)))]
      : [...incoming.options]
    runtimeRelationEditor.value = {
      ...latest,
      relationOptions: { ...latest.relationOptions, [relationCode]: { ...incoming, options: merged } },
      relationOptionsLoading: { ...latest.relationOptionsLoading, [relationCode]: false },
      relationOptionsErrors: { ...latest.relationOptionsErrors, [relationCode]: '' },
    }
  } catch (cause) {
    const latest = runtimeRelationEditor.value
    if (generation === runtimeRelationEditorGeneration.value && latest
        && latest.relationOptionsRequestIds[relationCode] === requestId) {
      runtimeRelationEditor.value = {
        ...latest,
        relationOptionsLoading: { ...latest.relationOptionsLoading, [relationCode]: false },
        relationOptionsErrors: {
          ...latest.relationOptionsErrors,
          [relationCode]: cause instanceof Error ? cause.message : '关联选项读取失败。',
        },
      }
    }
  }
}
function searchRuntimeRelationEditorOptions(relationCode: string, query: string) {
  void loadRuntimeRelationEditorOptions(relationCode, query, 1)
}
function loadMoreRuntimeRelationEditorOptions(relationCode: string) {
  const editor = runtimeRelationEditor.value
  const current = editor?.relationOptions[relationCode]
  if (!editor || !current || current.page * current.pageSize >= current.total
      || editor.relationOptionsLoading[relationCode]) return
  void loadRuntimeRelationEditorOptions(relationCode, editor.relationSearch[relationCode] ?? '', current.page + 1)
}
async function reloadRuntimeRelationRecord() {
  const editor = runtimeRelationEditor.value
  if (!editor || runtimeRelationEditorSaving.value || runtimeRelationEditorLoading.value) return
  if (!window.confirm('重新加载将用服务器当前数据替换本地编辑草稿，是否继续？')) return
  const generation = ++runtimeRelationEditorGeneration.value
  runtimeRelationEditorLoading.value = true
  runtimeRelationEditorError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + editor.modelId + '/records/' + editor.recordId, {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<Record<string, unknown>>
    if (!response.ok || !body.success) throw new Error(body.message || '服务器记录重新加载失败。')
    if (generation !== runtimeRelationEditorGeneration.value || !runtimeRelationEditor.value
        || runtimeRelationEditor.value.nodeKey !== editor.nodeKey) return
    const expectedVersion = Number(body.data.version)
    if (!Number.isSafeInteger(expectedVersion) || expectedVersion < 1) {
      throw new Error('服务器记录缺少有效版本号，已停止重新加载。')
    }
    const serverRecord = body.data as Record<string, unknown> & { version: number }
    const writableFields = editor.contract.fields.filter(field =>
      (field.readPermission === null || hasPermission(field.readPermission))
      && (field.writePermission === null || hasPermission(field.writePermission)))
    const values = Object.fromEntries(writableFields.map(field => [
      field.fieldCode, serverRecord[field.fieldCode] ?? '',
    ]))
    runtimeRelationEditor.value = {
      ...editor, record: serverRecord, expectedVersion, values,
      relationOptions: {}, relationSearch: {}, relationOptionsLoading: {},
      relationOptionsErrors: {}, relationOptionsRequestIds: {},
    }
    runtimeRelationEditorConflict.value = false
    await Promise.all(editor.contract.relations.filter(relation => {
      const field = writableFields.find(item => item.fieldCode === relation.sourceFieldCode)
      return Boolean(field)
    }).map(relation => loadRuntimeRelationEditorOptions(relation.relationCode)))
    if (generation === runtimeRelationEditorGeneration.value) {
      runtimeRelationEditorError.value = '已加载服务器最新版本；本地草稿已被替换，请核对后再保存。'
    }
  } catch (cause) {
    if (generation === runtimeRelationEditorGeneration.value) {
      runtimeRelationEditorError.value = cause instanceof Error ? cause.message : '服务器记录重新加载失败。'
    }
  } finally {
    if (generation === runtimeRelationEditorGeneration.value) runtimeRelationEditorLoading.value = false
  }
}
async function saveRuntimeRelationRecord() {
  const editor = runtimeRelationEditor.value
  if (!editor || runtimeRelationEditorSaving.value || !runtimeRelationEditorCanUpdate.value) return
  const updatePermission = editor.contract.operations.find(item => item.operation === 'UPDATE')?.requiredPermission
  if (!updatePermission || !hasPermission(updatePermission)) {
    runtimeRelationEditorError.value = '当前账号已不具备该模型的更新权限。'
    return
  }
  const writableFields = runtimeRelationEditorFields.value
  const values: Record<string, unknown> = {}
  try {
    for (const relation of editor.contract.relations) {
      const field = writableFields.find(item => item.fieldCode === relation.sourceFieldCode)
      if (!field) continue
      const selected = editor.values[field.fieldCode]
      const previous = editor.record[field.fieldCode]
      const unchanged = String(selected ?? '') === String(previous ?? '')
      if (field.requiredOnCreate && (selected === null || selected === undefined || selected === '')) {
        throw new Error('关联字段“' + field.fieldName + '”为必填项，不能解除关联。')
      }
      if (unchanged || selected === null || selected === undefined || selected === '') continue
      const options = editor.relationOptions[relation.relationCode]
      if (!options || !options.options.some(option => String(option.value) === String(selected))) {
        throw new Error('关联字段“' + field.fieldName + '”的目标值尚未从当前可访问选项中确认，请重新搜索并选择。')
      }
    }
    for (const field of writableFields) {
      if (Object.prototype.hasOwnProperty.call(editor.values, field.fieldCode)) {
        values[field.fieldCode] = runtimePayloadValue(field, editor.values[field.fieldCode])
      }
    }
  } catch (cause) {
    runtimeRelationEditorError.value = cause instanceof Error ? cause.message : '字段值无效。'
    return
  }
  if (!Object.keys(values).length) {
    runtimeRelationEditorError.value = '没有可提交的字段，请检查字段写入权限。'
    return
  }
  runtimeRelationEditorSaving.value = true
  runtimeRelationEditorError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + editor.modelId + '/records/' + editor.recordId, {
      method: 'PUT', credentials: 'same-origin',
      headers: { ...await csrfHeaders(), 'Content-Type': 'application/json' },
      body: JSON.stringify({ expectedVersion: editor.expectedVersion, values }),
    })
    const body = await response.json() as ApiEnvelope<{ recordId: number; version: number }>
    if (!response.ok || !body.success) {
      if (response.status === 409) {
        runtimeRelationEditorConflict.value = true
        throw new Error(body.message || '记录已被其他操作更新，当前草稿已保留。可重新加载服务器版本后再编辑。')
      }
      throw new Error(body.message || '关联记录更新失败。')
    }
    runtimeRelationEditorConflict.value = false
    let nextRecord: typeof editor.record = { ...editor.record, ...values, version: body.data.version }
    try {
      const refreshed = await fetch('/api/v1/developer/models/' + editor.modelId + '/records/' + editor.recordId, {
        credentials: 'same-origin', headers: { Accept: 'application/json' },
      })
      const refreshedBody = await refreshed.json() as ApiEnvelope<Record<string, unknown>>
      const refreshedRecord = refreshedBody.data as Record<string, unknown> & { version: number }
      if (refreshed.ok && refreshedBody.success
          && Number(refreshedRecord.version) >= Number(body.data.version)) {
        nextRecord = refreshedRecord
      } else {
        runtimeRelationEditorError.value = '记录已保存，但服务器最新数据暂时无法重新读取；导航已使用本次提交结果，请稍后刷新。'
      }
    } catch {
      runtimeRelationEditorError.value = '记录已保存，但服务器最新数据暂时无法重新读取；导航已使用本次提交结果，请稍后刷新。'
    }
    const nodeIndex = runtimeRelationNavigator.value.findIndex(node =>
      node.modelId + ':' + node.recordId === editor.nodeKey)
    const changedRelationFields = editor.contract.relations.some(relation => {
      const fieldCode = relation.sourceFieldCode
      return Object.prototype.hasOwnProperty.call(values, fieldCode)
        && String(values[fieldCode] ?? '') !== String(editor.record[fieldCode] ?? '')
    })
    if (nodeIndex >= 0) {
      if (changedRelationFields && nodeIndex < runtimeRelationNavigator.value.length - 1) {
        runtimeRelationNavigatorGeneration.value += 1
        runtimeRelationNavigator.value = runtimeRelationNavigator.value.slice(0, nodeIndex + 1)
        runtimeRelationNavigatorBusy.value = ''
        runtimeRelationNavigatorError.value = '关联字段已变更，原有下级导航已失效；请从更新后的记录重新展开。'
      }
      runtimeRelationNavigator.value = runtimeRelationNavigator.value.map((node, index) =>
        index === nodeIndex ? { ...node, record: nextRecord } : node)
    }
    runtimeRelationEditorGeneration.value += 1
    runtimeRelationEditor.value = null
    runtimeRelationEditorConflict.value = false
    dataModelMessage.value = '关联记录 #' + body.data.recordId + ' 已更新至版本 v' + body.data.version + '。'
  } catch (cause) {
    runtimeRelationEditorError.value = cause instanceof Error ? cause.message : '关联记录更新失败。'
  } finally {
    runtimeRelationEditorSaving.value = false
  }
}
function closeRuntimeRelationRecordEditor() {
  if (runtimeRelationEditorSaving.value || !confirmDiscardRuntimeRelationEditorChanges()) return
  runtimeRelationEditorGeneration.value += 1
  runtimeRelationEditorLoading.value = false
  runtimeRelationEditor.value = null
  runtimeRelationEditorConflict.value = false
  runtimeRelationEditorError.value = ''
}
function closeRuntimeRelationNavigator() {
  if (runtimeRelationEditorSaving.value || !confirmDiscardRuntimeRelationEditorChanges()) return
  runtimeRelationEditorGeneration.value += 1
  runtimeRelationEditorLoading.value = false
  runtimeRelationNavigatorGeneration.value += 1
  runtimeRelationNavigator.value = []
  runtimeRelationNavigatorError.value = ''
  runtimeRelationNavigatorBusy.value = ''
  runtimeRelationNavigatorLoading.value = false
  runtimeRelationEditor.value = null
  runtimeRelationEditorConflict.value = false
  runtimeRelationEditorError.value = ''
}
async function loadRuntimeRecordPage(page: number, modelId = modelDraftId.value, releaseNumber = runtimeRecordRelease.value) {
  if (modelId === null || releaseNumber === null) return
  runtimeRecordPageLoading.value = true
  runtimeRecordError.value = ''
  try {
    const params = new URLSearchParams({ page: String(page), pageSize: '20', q: runtimeRecordSearch.value.trim() })
    const response = await fetch('/api/v1/developer/models/' + modelId + '/records?' + params.toString(), {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<RuntimeRecordPage>
    if (!response.ok || !body.success) throw new Error(body.message || '业务记录读取失败。')
    if (modelDraftId.value === modelId && runtimeRecordRelease.value === releaseNumber) {
      runtimeRecordPage.value = body.data
      runtimeRecordPageNumber.value = page
    }
  } catch (cause) {
    runtimeRecordError.value = cause instanceof Error ? cause.message : '业务记录读取失败。'
  } finally {
    runtimeRecordPageLoading.value = false
  }
}
function startRuntimeRecordCreate() {
  if (!runtimeCan('CREATE')) return
  runtimeRecordEditorGeneration.value += 1
  runtimeRecordEditing.value = null
  runtimeRecordExpectedVersion.value = null
  runtimeRecordValues.value = {}
  runtimeRecordEditorOpen.value = true
  runtimeRecordError.value = ''
}
async function startRuntimeRecordEdit(record: Record<string, unknown>) {
  if (!runtimeCan('UPDATE') || !runtimeCan('READ') || modelDraftId.value === null) return
  const modelId = modelDraftId.value
  const generation = ++runtimeRecordEditorGeneration.value
  const recordId = Number(record.id)
  if (!Number.isSafeInteger(recordId) || recordId < 1) {
    runtimeRecordError.value = '记录缺少有效 ID，无法编辑。'
    return
  }
  runtimeRecordEditorOpen.value = false
  runtimeRecordEditing.value = null
  runtimeRecordError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId + '/records/' + recordId, {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<Record<string, unknown>>
    if (!response.ok || !body.success) throw new Error(body.message || '业务记录详情读取失败。')
    if (generation !== runtimeRecordEditorGeneration.value || modelDraftId.value !== modelId) return
    runtimeRecordEditing.value = body.data
    runtimeRecordExpectedVersion.value = Number(body.data.version)
    runtimeRecordValues.value = Object.fromEntries(runtimeVisibleFields.value
      .filter(runtimeFieldCanWrite)
      .map(field => [field.fieldCode, body.data[field.fieldCode] ?? '']))
    const relations = modelCrudContract.value?.relations ?? []
    const relationResults = await Promise.allSettled(relations.map(async relation => {
      const relationResponse = await fetch('/api/v1/developer/models/' + modelId + '/records/' + recordId + '/relations/' + encodeURIComponent(relation.relationCode), {
        credentials: 'same-origin', headers: { Accept: 'application/json' },
      })
      const relationBody = await relationResponse.json() as ApiEnvelope<RuntimeRelationRecord>
      if (!relationResponse.ok || !relationBody.success) throw new Error(relationBody.message || '当前关联记录读取失败。')
      return [relation, relationBody.data] as const
    }))
    if (generation !== runtimeRecordEditorGeneration.value || modelDraftId.value !== modelId) return
    const options = { ...runtimeRelationOptions.value }
    relationResults.forEach(result => {
      if (result.status !== 'fulfilled') return
      const [relation, detail] = result.value
      const targetRecord = detail.targetRecord
      if (!targetRecord) return
      const targetValue = relation.targetFieldCode === 'id'
        ? targetRecord.id : targetRecord[relation.targetFieldCode]
      if (targetValue === null || targetValue === undefined) return
      const labelValue = runtimeRelationOptions.value[relation.relationCode]?.labelFieldCode
        ? targetRecord[runtimeRelationOptions.value[relation.relationCode].labelFieldCode!]
        : targetValue
      const existing = options[relation.relationCode]
      const option = { value: targetValue, label: labelValue === null || labelValue === undefined ? String(targetValue) : String(labelValue) }
      options[relation.relationCode] = existing
        ? { ...existing, options: existing.options.some(item => String(item.value) === String(targetValue))
          ? existing.options : [option, ...existing.options] }
        : { relationCode: relation.relationCode, targetModelId: relation.targetModelId,
            targetFieldCode: relation.targetFieldCode, labelFieldCode: null, page: 1, pageSize: 50, total: 1, options: [option] }
    })
    for (const relation of relations) {
      const currentValue = body.data[relation.sourceFieldCode]
      if (currentValue === null || currentValue === undefined || currentValue === '') continue
      const existing = options[relation.relationCode]
      if (existing?.options.some(item => String(item.value) === String(currentValue))) continue
      const fallback = { value: currentValue, label: '当前关联记录 · ' + String(currentValue) }
      options[relation.relationCode] = existing
        ? { ...existing, options: [fallback, ...existing.options] }
        : { relationCode: relation.relationCode, targetModelId: relation.targetModelId,
            targetFieldCode: relation.targetFieldCode, labelFieldCode: null, page: 1, pageSize: 50, total: 1, options: [fallback] }
    }
    if (generation !== runtimeRecordEditorGeneration.value || modelDraftId.value !== modelId) return
    runtimeRelationOptions.value = options
    runtimeRecordEditorOpen.value = true
  } catch (cause) {
    if (generation === runtimeRecordEditorGeneration.value && modelDraftId.value === modelId) {
      runtimeRecordError.value = cause instanceof Error ? cause.message : '业务记录详情读取失败。'
    }
  }
}
function setRuntimeRecordValue(fieldCode: string, value: unknown) {
  runtimeRecordValues.value = { ...runtimeRecordValues.value, [fieldCode]: value }
}
function runtimePayloadValue(field: ModelCrudContract['fields'][number], raw: unknown): unknown {
  if (raw === '' || raw === null || raw === undefined) return null
  if (field.sourceType === 'INTEGER' || field.sourceType === 'DECIMAL') {
    const value = Number(raw)
    if (!Number.isFinite(value)) throw new Error(field.fieldName + '必须是有效数字。')
    return value
  }
  if (field.sourceType === 'BOOLEAN') return raw === true || raw === 'true'
  return raw
}
async function saveRuntimeRecord() {
  if (modelDraftId.value === null || runtimeRecordSaving.value || !modelCrudContract.value) return
  const creating = runtimeRecordEditing.value === null
  const operation = creating ? 'CREATE' : 'UPDATE'
  if (!runtimeCan(operation) || (!creating && !runtimeCan('READ'))) return
  const values: Record<string, unknown> = {}
  try {
    const writableFields = runtimeVisibleFields.value.filter(runtimeFieldCanWrite)
    for (const relation of modelCrudContract.value.relations) {
      const field = writableFields.find(item => item.fieldCode === relation.sourceFieldCode)
      if (!field) continue
      const currentValue = runtimeRecordValues.value[field.fieldCode]
      const unchangedExistingValue = !creating && String(currentValue ?? '') === String(runtimeRecordEditing.value?.[field.fieldCode] ?? '')
      if (!runtimeRelationOptions.value[relation.relationCode] && !unchangedExistingValue) {
        throw new Error(runtimeRelationOptionsErrors.value[relation.relationCode] || '关联选项尚未加载，暂时不能提交该关联字段。')
      }
    }
    for (const field of writableFields) {
      if (Object.prototype.hasOwnProperty.call(runtimeRecordValues.value, field.fieldCode)) {
        values[field.fieldCode] = runtimePayloadValue(field, runtimeRecordValues.value[field.fieldCode])
      }
    }
  } catch (cause) {
    runtimeRecordError.value = cause instanceof Error ? cause.message : '字段值无效。'
    return
  }
  if (!Object.keys(values).length) {
    runtimeRecordError.value = '没有可提交的字段，请检查字段写入权限。'
    return
  }
  runtimeRecordSaving.value = true
  runtimeRecordError.value = ''
  try {
    const modelId = modelDraftId.value
    const recordId = Number(runtimeRecordEditing.value?.id)
    const response = await fetch('/api/v1/developer/models/' + modelId + '/records' +
      (creating ? '' : '/' + recordId), {
      method: creating ? 'POST' : 'PUT', credentials: 'same-origin',
      headers: { ...await csrfHeaders(), 'Content-Type': 'application/json' },
      body: JSON.stringify(creating ? { values } : { expectedVersion: runtimeRecordExpectedVersion.value, values }),
    })
    const body = await response.json() as ApiEnvelope<{ recordId: number; version: number }>
    if (!response.ok || !body.success) throw new Error(body.message || '业务记录保存失败。')
    runtimeRecordEditorOpen.value = false
    dataModelMessage.value = creating
      ? '业务记录 #' + body.data.recordId + ' 已创建。'
      : '业务记录 #' + body.data.recordId + ' 已更新至版本 v' + body.data.version + '。'
    await loadRuntimeRecordPage(runtimeRecordPageNumber.value)
  } catch (cause) {
    runtimeRecordError.value = cause instanceof Error ? cause.message : '业务记录保存失败。'
  } finally {
    runtimeRecordSaving.value = false
  }
}
async function softDeleteRuntimeRecord(record: Record<string, unknown>) {
  if (!runtimeCanDelete.value || modelDraftId.value === null || runtimeRecordDeleteBusy.value !== null) return
  const recordId = Number(record.id)
  const expectedVersion = Number(record.version)
  if (!Number.isSafeInteger(recordId) || recordId < 1 || !Number.isSafeInteger(expectedVersion) || expectedVersion < 1) {
    runtimeRecordError.value = '记录 ID 或版本无效，无法移入回收站。'
    return
  }
  if (!window.confirm('确认将业务记录 #' + recordId + ' 移入回收站？记录不会被物理删除，可以在回收站中恢复。')) return
  runtimeRecordDeleteBusy.value = recordId
  runtimeRecordError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + modelDraftId.value + '/records/' + recordId +
      '?expectedVersion=' + expectedVersion, {
      method: 'DELETE', credentials: 'same-origin', headers: await csrfHeaders(),
    })
    const body = await response.json() as ApiEnvelope<{ recordId: number; version: number; state: string }>
    if (!response.ok || !body.success) throw new Error(body.message || '移入回收站失败。')
    dataModelMessage.value = '业务记录 #' + recordId + ' 已移入回收站，可在模型回收站中恢复。'
    await loadRuntimeRecordPage(runtimeRecordPageNumber.value)
  } catch (cause) {
    runtimeRecordError.value = cause instanceof Error ? cause.message : '移入回收站失败。'
  } finally {
    runtimeRecordDeleteBusy.value = null
  }
}
function closeRuntimeRecordEditor() {
  if (runtimeRecordSaving.value) return
  runtimeRecordEditorGeneration.value += 1
  runtimeRecordEditorOpen.value = false
  runtimeRecordEditing.value = null
  runtimeRecordValues.value = {}
}
function closeRuntimeRecordWorkbench() {
  runtimeRecordEditorGeneration.value += 1
  runtimeRecordRelease.value = null
  runtimeRecordPage.value = null
  runtimeRecordEditorOpen.value = false
  runtimeRecordEditing.value = null
  runtimeRecordValues.value = {}
}
async function loadModelCrudContract(releaseNumber: number) {
  if (modelDraftId.value === null || modelCrudContractLoading.value !== null) return
  const modelId = modelDraftId.value
  modelCrudContractLoading.value = releaseNumber
  modelCrudContract.value = null
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId + '/releases/' + releaseNumber + '/crud-contract', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<ModelCrudContract>
    if (!response.ok || !body.success) throw new Error(body.message || 'CRUD API 契约生成失败。')
    if (modelDraftId.value === modelId) modelCrudContract.value = body.data
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : 'CRUD API 契约暂时不可用。'
  } finally {
    modelCrudContractLoading.value = null
  }
}
async function loadModelCrudSourcePreview(releaseNumber: number) {
  if (modelDraftId.value === null || modelCrudSourcePreviewLoading.value !== null) return
  const modelId = modelDraftId.value
  modelCrudSourcePreviewLoading.value = releaseNumber
  modelCrudSourcePreview.value = null
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId + '/releases/' + releaseNumber + '/source-preview', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<ModelCrudSourcePreview>
    if (!response.ok || !body.success) throw new Error(body.message || 'CRUD 源码预览生成失败。')
    if (modelDraftId.value === modelId) modelCrudSourcePreview.value = body.data
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : 'CRUD 源码预览暂时不可用。'
  } finally {
    modelCrudSourcePreviewLoading.value = null
  }
}
async function loadModelOpenApiPreview(releaseNumber: number) {
  if (modelDraftId.value === null || modelOpenApiPreviewLoading.value !== null) return
  const modelId = modelDraftId.value
  modelOpenApiPreviewLoading.value = releaseNumber
  modelOpenApiPreview.value = null
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId + '/releases/' + releaseNumber + '/openapi', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<ModelOpenApiPreview>
    if (!response.ok || !body.success) throw new Error(body.message || 'OpenAPI 文档生成失败。')
    if (modelDraftId.value === modelId) modelOpenApiPreview.value = body.data
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : 'OpenAPI 文档暂时不可用。'
  } finally {
    modelOpenApiPreviewLoading.value = null
  }
}
async function copyModelOpenApiDocument() {
  if (!modelOpenApiPreview.value) return
  try {
    await navigator.clipboard.writeText(modelOpenApiPreview.value.document)
    dataModelMessage.value = 'OpenAPI JSON 已复制。'
  } catch {
    dataModelError.value = '复制失败，请手动选择文档内容。'
  }
}
async function loadModelReleaseDdlPlan(releaseNumber: number) {
  if (modelDraftId.value === null || modelReleaseDdlPlanLoading.value !== null) return
  const modelId = modelDraftId.value
  modelReleaseDdlPlanLoading.value = releaseNumber
  modelReleaseDdlPlan.value = null
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + modelId + '/releases/' + releaseNumber + '/ddl-plan', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<ModelReleaseDdlPlan>
    if (!response.ok || !body.success) throw new Error(body.message || 'DDL 安装预检读取失败。')
    if (modelDraftId.value === modelId) modelReleaseDdlPlan.value = body.data
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : 'DDL 安装预检暂时不可用。'
  } finally {
    modelReleaseDdlPlanLoading.value = null
  }
}
async function publishModelDraft() {
  if (modelDraftId.value === null || modelDraftStatus.value !== 'DRAFT' || modelPublishing.value || modelSaving.value) return
  if (!window.confirm('将当前模型定义发布为不可变版本快照？此操作不会创建物理业务表。')) return
  modelPublishing.value = true
  dataModelError.value = ''
  dataModelMessage.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/developer/models/' + modelDraftId.value + '/releases', {
      method: 'POST', credentials: 'same-origin', headers,
      body: JSON.stringify({ expectedVersion: modelDraftVersion.value }),
    })
    const body = await response.json() as ApiEnvelope<ModelRelease>
    if (!response.ok || !body.success) throw new Error(body.message || '模型版本发布失败。')
    await loadDataModels()
    await openDataModel(modelDraftId.value)
    dataModelMessage.value = '模型版本 v' + body.data.releaseNumber + ' 已发布并生成不可变快照；尚未创建物理业务表。'
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '模型版本发布失败。'
  } finally {
    modelPublishing.value = false
  }
}
async function saveModelDraft() {
  if (modelSaving.value) return
  dataModelError.value = ''
  dataModelMessage.value = ''
  if (!modelDraftName.value.trim()) { dataModelError.value = '请填写模型名称。'; return }
  if (modelDraftFields.value.length > 100) { dataModelError.value = '单个模型最多支持100个字段。'; return }
  modelSaving.value = true
  try {
    const headers = await csrfHeaders()
    const payload = {
      ...(modelDraftId.value === null ? { modelCode: modelDraftCode.value.trim() } : { expectedVersion: modelDraftVersion.value }),
      modelName: modelDraftName.value.trim(),
      description: modelDraftDescription.value,
      fields: modelDraftFields.value.map((field, index) => ({
        ...field, fieldCode: field.fieldCode.trim(), fieldName: field.fieldName.trim(), sortOrder: index,
      })),
    }
    const response = await fetch(
      modelDraftId.value === null ? '/api/v1/developer/models' : '/api/v1/developer/models/' + modelDraftId.value,
      { method: modelDraftId.value === null ? 'POST' : 'PUT', credentials: 'same-origin',
        headers, body: JSON.stringify(payload) },
    )
    const body = await response.json() as ApiEnvelope<number | boolean>
    if (!response.ok || !body.success) throw new Error(body.message || '数据模型草稿保存失败。')
    const savedId = modelDraftId.value ?? Number(body.data)
    await loadDataModels()
    await openDataModel(savedId)
    dataModelMessage.value = '模型草稿已保存。当前只保存元数据，不会创建或修改业务数据表。'
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '数据模型草稿保存失败。'
  } finally {
    modelSaving.value = false
  }
}
async function loadModelMigrationPlan() {
  if (modelDraftId.value === null || modelDraftStatus.value !== 'DRAFT' || modelMigrationLoading.value) return
  modelMigrationLoading.value = true
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + modelDraftId.value + '/migration-plan', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<ModelMigrationPlan>
    if (!response.ok || !body.success) throw new Error(body.message || '迁移计划读取失败。')
    modelMigrationPlan.value = body.data
    await loadModelMigrationRecords()
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '迁移计划暂时不可用。'
  } finally {
    modelMigrationLoading.value = false
  }
}
async function loadModelMigrationRecords() {
  if (modelDraftId.value === null) return
  const response = await fetch('/api/v1/developer/models/' + modelDraftId.value + '/migration-records', {
    credentials: 'same-origin', headers: { Accept: 'application/json' },
  })
  const body = await response.json() as ApiEnvelope<ModelMigrationRecord[]>
  if (!response.ok || !body.success) throw new Error(body.message || '迁移记录读取失败。')
  modelMigrationRecords.value = body.data
  const approvalResponse = await fetch('/api/v1/developer/models/' + modelDraftId.value + '/migration-approvals', {
    credentials: 'same-origin', headers: { Accept: 'application/json' },
  })
  const approvalBody = await approvalResponse.json() as ApiEnvelope<ModelMigrationApproval[]>
  if (!approvalResponse.ok || !approvalBody.success) throw new Error(approvalBody.message || '迁移审批记录读取失败。')
  modelMigrationApprovals.value = approvalBody.data
  const taskResponse = await fetch('/api/v1/developer/models/' + modelDraftId.value + '/migration-tasks', {
    credentials: 'same-origin', headers: { Accept: 'application/json' },
  })
  const taskBody = await taskResponse.json() as ApiEnvelope<ModelMigrationTask[]>
  if (!taskResponse.ok || !taskBody.success) throw new Error(taskBody.message || '迁移任务读取失败。')
  modelMigrationTasks.value = taskBody.data
}
async function prepareModelMigrationTask(recordId: number) {
  if (modelMigrationTaskBusy.value !== null) return
  modelMigrationTaskBusy.value = recordId
  dataModelError.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/developer/models/migration-records/' + recordId + '/tasks', {
      method: 'POST', credentials: 'same-origin', headers,
    })
    const body = await response.json() as ApiEnvelope<ModelMigrationTask>
    if (!response.ok || !body.success) throw new Error(body.message || '迁移任务准备失败。')
    await loadModelMigrationRecords()
    dataModelMessage.value = body.data.created
      ? '迁移任务已准备。当前仅建立任务与审计记录，不会执行 SQL。'
      : '该迁移计划已有任务，已返回原任务（幂等处理）。'
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '迁移任务准备失败。'
  } finally {
    modelMigrationTaskBusy.value = null
  }
}
async function inspectModelMigrationTask(taskId: number) {
  if (modelMigrationTaskInspecting.value !== null) return
  modelMigrationTaskInspecting.value = taskId
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/migration-tasks/' + taskId + '/inspection', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<ModelMigrationTaskInspection>
    if (!response.ok || !body.success) throw new Error(body.message || '迁移任务检查失败。')
    modelMigrationTaskInspections.value = {
      ...modelMigrationTaskInspections.value, [taskId]: body.data,
    }
    if (body.data.installManifestSha256 && body.data.installDatabaseName) {
      modelMigrationTaskManifestBindings.value = {
        ...modelMigrationTaskManifestBindings.value,
        [taskId]: {
          taskId, modelId: body.data.modelId,
          releaseNumber: body.data.installReleaseNumber || 0,
          installManifestSha256: body.data.installManifestSha256,
          databaseName: body.data.installDatabaseName,
          targetSchema: body.data.installSchemaName,
          statementCount: body.data.installManifestStatementCount,
          integrityVerified: body.data.installManifestIntegrityVerified,
          executionAvailable: body.data.executionAvailable,
          newlyBound: false,
        },
      }
    } else {
      const remainingBindings = { ...modelMigrationTaskManifestBindings.value }
      delete remainingBindings[taskId]
      modelMigrationTaskManifestBindings.value = remainingBindings
    }
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '迁移任务检查失败。'
  } finally {
    modelMigrationTaskInspecting.value = null
  }
}
async function bindModelMigrationTaskInstallManifest(taskId: number) {
  if (modelMigrationTaskManifestBusy.value !== null) return
  modelMigrationTaskManifestBusy.value = taskId
  dataModelError.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/developer/models/migration-tasks/' + taskId + '/install-manifest', {
      method: 'POST', credentials: 'same-origin', headers,
    })
    const body = await response.json() as ApiEnvelope<ModelInstallManifestBinding>
    if (!response.ok || !body.success) throw new Error(body.message || '安装清单绑定失败。')
    modelMigrationTaskManifestBindings.value = {
      ...modelMigrationTaskManifestBindings.value, [taskId]: body.data,
    }
    dataModelMessage.value = body.data.newlyBound
      ? '环境化安装清单已绑定到迁移任务；未执行任何 DDL。'
      : '任务已绑定相同的环境化安装清单；本次为幂等确认，未执行任何 DDL。'
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '安装清单绑定失败。'
  } finally {
    modelMigrationTaskManifestBusy.value = null
  }
}
async function loadModelMigrationTaskEvents(taskId: number, loadMore = false) {
  if (modelMigrationTaskEventsBusy.value !== null) return
  modelMigrationTaskEventsBusy.value = taskId
  dataModelError.value = ''
  try {
    const current = modelMigrationTaskEvents.value[taskId] || []
    const afterId = loadMore && current.length ? current[current.length - 1].id : 0
    const response = await fetch('/api/v1/developer/models/migration-tasks/' + taskId
      + '/events?afterId=' + afterId + '&limit=100', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<ModelMigrationTaskEvent[]>
    if (!response.ok || !body.success) throw new Error(body.message || '任务事件读取失败。')
    modelMigrationTaskEvents.value = {
      ...modelMigrationTaskEvents.value,
      [taskId]: loadMore ? [...current, ...body.data] : body.data,
    }
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '任务事件读取失败。'
  } finally {
    modelMigrationTaskEventsBusy.value = null
  }
}
async function loadModelMigrationExecutionAttempts(taskId: number, loadMore = false) {
  if (modelMigrationExecutionAttemptsBusy.value !== null) return
  modelMigrationExecutionAttemptsBusy.value = taskId
  dataModelError.value = ''
  try {
    const current = modelMigrationExecutionAttempts.value[taskId] || []
    const afterId = loadMore && current.length ? current[current.length - 1].id : 0
    const response = await fetch('/api/v1/developer/models/migration-tasks/' + taskId
      + '/execution-attempts?afterId=' + afterId + '&limit=100', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<ModelMigrationExecutionAttempt[]>
    if (!response.ok || !body.success) throw new Error(body.message || '执行尝试审计读取失败。')
    modelMigrationExecutionAttempts.value = {
      ...modelMigrationExecutionAttempts.value,
      [taskId]: loadMore ? [...current, ...body.data] : body.data,
    }
    modelMigrationExecutionAttemptsHasMore.value = {
      ...modelMigrationExecutionAttemptsHasMore.value,
      [taskId]: body.data.length === 100,
    }
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '执行尝试审计读取失败。'
  } finally {
    modelMigrationExecutionAttemptsBusy.value = null
  }
}
async function recordBlockedModelMigrationExecutionAttempt(taskId: number) {
  if (modelMigrationExecutionAttemptRecording.value !== null) return
  const confirmed = window.confirm('当前版本不会执行任何 DDL。继续后只会写入一条“执行被禁用”的不可变审计记录，不会创建或修改业务表。是否继续？')
  if (!confirmed) return
  modelMigrationExecutionAttemptRecording.value = taskId
  dataModelError.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/developer/models/migration-tasks/' + taskId + '/execution-attempts', {
      method: 'POST', credentials: 'same-origin', headers,
      body: JSON.stringify({ idempotencyKey: 'ui:' + crypto.randomUUID() }),
    })
    const body = await response.json() as ApiEnvelope<ModelMigrationExecutionAttempt>
    if (!response.ok || !body.success) throw new Error(body.message || '执行请求审计写入失败。')
    await loadModelMigrationExecutionAttempts(taskId)
    dataModelMessage.value = '执行请求已被安全策略阻断，并写入不可变审计记录；没有执行 SQL。'
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '执行请求审计写入失败。'
  } finally {
    modelMigrationExecutionAttemptRecording.value = null
  }
}
async function cancelModelMigrationTask(taskId: number) {
  if (modelMigrationTaskCancelling.value !== null) return
  modelMigrationTaskCancelling.value = taskId
  dataModelError.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/developer/models/migration-tasks/' + taskId + '/cancel', {
      method: 'POST', credentials: 'same-origin', headers,
    })
    const body = await response.json() as ApiEnvelope<ModelMigrationTask>
    if (!response.ok || !body.success) throw new Error(body.message || '取消迁移任务失败。')
    modelMigrationTasks.value = modelMigrationTasks.value.map(task =>
      task.id === taskId ? { ...task, status: 'CANCELLED', executionEnabled: false } : task)
    dataModelMessage.value = '迁移任务已取消，未执行 SQL。'
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '取消迁移任务失败。'
  } finally {
    modelMigrationTaskCancelling.value = null
  }
}
async function preflightModelMigration(recordId: number) {
  if (modelMigrationPreflightBusy.value !== null) return
  modelMigrationPreflightBusy.value = recordId
  dataModelError.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/developer/models/migration-records/' + recordId + '/preflight', {
      method: 'POST', credentials: 'same-origin', headers,
    })
    const body = await response.json() as ApiEnvelope<ModelMigrationPreflight>
    if (!response.ok || !body.success) throw new Error(body.message || '迁移预检失败。')
    modelMigrationPreflights.value = { ...modelMigrationPreflights.value, [recordId]: body.data }
    dataModelMessage.value = body.data.reviewReady
      ? '预检证据已保存，有效期至 ' + new Date(body.data.expiresAt).toLocaleString() + '。'
      : '预检证据已保存，但当前存在阻断项，不能准备迁移任务。'
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '迁移预检失败。'
  } finally {
    modelMigrationPreflightBusy.value = null
  }
}
async function loadModelMigrationPreflightHistory(recordId: number, loadMore = false) {
  if (modelMigrationPreflightHistoryBusy.value !== null) return
  modelMigrationPreflightHistoryBusy.value = recordId
  dataModelError.value = ''
  try {
    const current = modelMigrationPreflightHistory.value[recordId] || []
    const afterId = loadMore && current.length ? current[current.length - 1].id : 0
    const response = await fetch('/api/v1/developer/models/migration-records/' + recordId
      + '/preflight-evidence?afterId=' + afterId + '&limit=50', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<ModelMigrationPreflightHistoryItem[]>
    if (!response.ok || !body.success) throw new Error(body.message || '预检历史读取失败。')
    modelMigrationPreflightHistory.value = {
      ...modelMigrationPreflightHistory.value,
      [recordId]: loadMore ? [...current, ...body.data] : body.data,
    }
    modelMigrationPreflightHistoryHasMore.value = {
      ...modelMigrationPreflightHistoryHasMore.value,
      [recordId]: body.data.length === 50,
    }
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '预检历史读取失败。'
  } finally {
    modelMigrationPreflightHistoryBusy.value = null
  }
}
async function decideModelMigration(recordId: number, decision: 'approve' | 'reject') {
  if (modelMigrationDecisionBusy.value !== null) return
  const note = window.prompt(decision === 'approve' ? '填写审批说明（可留空）' : '填写拒绝原因（可留空）') ?? null
  if (note === null) return
  modelMigrationDecisionBusy.value = recordId
  dataModelError.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/developer/models/migration-records/' + recordId + '/' + decision, {
      method: 'POST', credentials: 'same-origin', headers, body: JSON.stringify({ note }),
    })
    const body = await response.json() as ApiEnvelope<ModelMigrationApproval>
    if (!response.ok || !body.success) throw new Error(body.message || '迁移审批提交失败。')
    await loadModelMigrationRecords()
    dataModelMessage.value = decision === 'approve' ? '迁移计划审批已通过，有效期24小时。' : '迁移计划已拒绝。'
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '迁移审批提交失败。'
  } finally {
    modelMigrationDecisionBusy.value = null
  }
}
async function recordModelMigrationPlan() {
  if (modelDraftId.value === null || modelMigrationRecording.value || modelSaving.value) return
  modelMigrationRecording.value = true
  dataModelError.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/developer/models/' + modelDraftId.value + '/migration-records', {
      method: 'POST', credentials: 'same-origin', headers,
    })
    const body = await response.json() as ApiEnvelope<ModelMigrationRecord>
    if (!response.ok || !body.success) throw new Error(body.message || '迁移计划留档失败。')
    await loadModelMigrationRecords()
    dataModelMessage.value = body.data.created ? '迁移计划已保存为不可变审计记录。' : '相同迁移计划已存在，未重复创建记录。'
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '迁移计划留档失败。'
  } finally {
    modelMigrationRecording.value = false
  }
}
async function previewModelSql() {
  if (modelDraftId.value === null || modelDraftStatus.value !== 'DRAFT' || modelPreviewLoading.value) return
  modelPreviewLoading.value = true
  dataModelError.value = ''
  try {
    const response = await fetch('/api/v1/developer/models/' + modelDraftId.value + '/preview', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<ModelSqlPreview>
    if (!response.ok || !body.success) throw new Error(body.message || 'SQL 预览生成失败。')
    modelPreview.value = body.data
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : 'SQL 预览暂时不可用。'
  } finally {
    modelPreviewLoading.value = false
  }
}
async function archiveDataModel() {
  if (modelDraftId.value === null || modelDraftStatus.value !== 'DRAFT' || modelSaving.value) return
  if (!window.confirm('归档后此模型草稿将变为只读，确定继续吗？')) return
  modelSaving.value = true
  dataModelError.value = ''
  dataModelMessage.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/developer/models/' + modelDraftId.value, {
      method: 'DELETE', credentials: 'same-origin', headers,
    })
    const body = await response.json() as ApiEnvelope<boolean>
    if (!response.ok || !body.success) throw new Error(body.message || '模型归档失败。')
    await loadDataModels()
    await openDataModel(modelDraftId.value)
    dataModelMessage.value = '模型草稿已归档，字段定义保留供审计与后续迁移使用。'
  } catch (cause) {
    dataModelError.value = cause instanceof Error ? cause.message : '模型归档失败。'
  } finally {
    modelSaving.value = false
  }
}

type AuditEvent = {
  id: number
  eventType: string
  actorUserId: number | null
  actorUsername: string | null
  actorDisplayName: string | null
  subjectUserId: number | null
  subjectUsername: string | null
  subjectDisplayName: string | null
  detailJson: string | null
  occurredAt: string | null
}
type AuditPage = { items: AuditEvent[]; total: number; page: number; size: number }
const auditEvents = ref<AuditEvent[]>([])
const auditTotal = ref(0)
const auditPage = ref(0)
const auditPageSize = 20
const auditEventType = ref('')
const auditActorUsername = ref('')
const auditSubjectUsername = ref('')
const auditFrom = ref('')
const auditTo = ref('')
const auditLoading = ref(false)
const auditLoaded = ref(false)
const auditError = ref('')
const auditExportLoading = ref(false)
const auditExportError = ref('')
const auditPageCount = computed(() => Math.max(1, Math.ceil(auditTotal.value / auditPageSize)))
type AuditChainVerification = { valid: boolean; checkedEvents: number; firstInvalidPosition: number | null; failureCode: string | null }
const chainVerification = ref<AuditChainVerification | null>(null)
const chainVerifyLoading = ref(false)
const chainVerifyError = ref('')
async function verifyAuditChain() {
  chainVerifyLoading.value = true
  chainVerifyError.value = ''
  try {
    const response = await fetch('/api/v1/audit/chain/verify', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<AuditChainVerification>
    if (!response.ok || !body.success) throw new Error(body.message || `审计链核验失败（HTTP ${response.status}）`)
    chainVerification.value = body.data
  } catch (cause) {
    chainVerifyError.value = cause instanceof Error ? cause.message : '审计链核验暂时不可用。'
  } finally {
    chainVerifyLoading.value = false
  }
}
async function exportAuditEvents() {
  if (auditExportLoading.value) return
  auditExportLoading.value = true
  auditExportError.value = ''
  const params = new URLSearchParams()
  if (auditEventType.value.trim()) params.set('eventType', auditEventType.value.trim())
  if (auditActorUsername.value.trim()) params.set('actorUsername', auditActorUsername.value.trim())
  if (auditSubjectUsername.value.trim()) params.set('subjectUsername', auditSubjectUsername.value.trim())
  if (auditFrom.value) params.set('from', new Date(auditFrom.value).toISOString())
  if (auditTo.value) params.set('to', new Date(auditTo.value).toISOString())
  try {
    const response = await fetch('/api/v1/audit/events/export?' + params.toString(), {
      credentials: 'same-origin', headers: { Accept: 'text/csv' },
    })
    if (!response.ok) {
      let message = '审计事件导出失败（HTTP ' + response.status + '）。'
      try {
        const body = await response.json() as Partial<ApiEnvelope<unknown>>
        if (body.message) message = body.message
      } catch { /* Keep the HTTP fallback for non-JSON errors. */ }
      if (response.status === 401 || response.status === 403) {
        message = '当前账号没有审计导出权限，或登录会话已失效。'
      }
      throw new Error(message)
    }
    const blob = await response.blob()
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = 'duno-audit-events-' + new Date().toISOString().replace(/[:.]/g, '-') + '.csv'
    document.body.appendChild(link)
    link.click()
    link.remove()
    window.setTimeout(() => URL.revokeObjectURL(url), 1000)
  } catch (cause) {
    auditExportError.value = cause instanceof Error ? cause.message : '审计事件导出失败，请稍后重试。'
  } finally {
    auditExportLoading.value = false
  }
}

async function loadAuditEvents(resetPage = false) {
  if (resetPage) auditPage.value = 0
  auditLoading.value = true
  auditError.value = ''
  const params = new URLSearchParams({ page: String(auditPage.value), size: String(auditPageSize) })
  if (auditEventType.value.trim()) params.set('eventType', auditEventType.value.trim())
  if (auditActorUsername.value.trim()) params.set('actorUsername', auditActorUsername.value.trim())
  if (auditSubjectUsername.value.trim()) params.set('subjectUsername', auditSubjectUsername.value.trim())
  if (auditFrom.value) params.set('from', new Date(auditFrom.value).toISOString())
  if (auditTo.value) params.set('to', new Date(auditTo.value).toISOString())
  try {
    const response = await fetch(`/api/v1/audit/events?${params.toString()}`, {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<AuditPage>
    if (!response.ok || !body.success) {
      if (response.status === 401 || response.status === 403) throw new Error('当前账号没有审计事件查看权限，或登录会话已失效。')
      throw new Error(body.message || `审计事件读取失败（HTTP ${response.status}）`)
    }
    auditEvents.value = body.data.items
    auditTotal.value = body.data.total
    auditLoaded.value = true
  } catch (cause) {
    auditError.value = cause instanceof Error ? cause.message : '审计事件暂时不可用。'
  } finally {
    auditLoading.value = false
  }
}

type BackupArtifact = { id: number; storageReference: string; sha256: string; sizeBytes: number; backupKind: string; status: string; createdBy: number; createdAt: string; attestedBy: number | null; attestedAt: string | null }
type BackupExecution = { executionId: number; status: string; backupArtifactId: number | null; startedBy: number; startedAt: string; completedAt: string | null; detail: string | null; progressStage: string; lastHeartbeatAt: string | null; durationMs: number | null; heartbeatAgeMs: number | null }
type RestoreExecution = { executionId: number; backupArtifactId: number; status: string; startedBy: number; startedAt: string; completedAt: string | null; targetDatabase: string; detail: string | null; progressStage: string; lastHeartbeatAt: string | null; durationMs: number | null; heartbeatAgeMs: number | null; verificationStatus: string | null; verificationCompletedAt: string | null; verifiedTableCount: number | null; verifiedMigrationVersion: string | null; verificationDetail: string | null }
type RetentionCandidate = { artifactId: number; storageReference: string; sha256: string; sizeBytes: number; backupKind: string; artifactStatus: string; createdAt: string; retentionRank: number; latestVerificationStatus: string | null; latestArchiveStatus: string | null; restoreExecutionCount: number; reason: string; eligible: boolean }
type RetentionPlan = { minimumAgeDays: number; retainLatestPerKind: number; totalArtifacts: number; returnedArtifacts: number; eligibleCandidateCount: number; evaluatedAt: string; candidates: RetentionCandidate[]; safetyNote: string }
type RestoreVerificationCheck = { name: string; status: string; detail?: string; table?: string; baselineRowCount?: number; restoredRowCount?: number; rowCountMatches?: boolean; baselineSha256?: string | null; restoredSha256?: string | null; sha256Matches?: boolean | null }
type QuarantinePendingReview = { executionId: number; deletionRequestId: number; quarantineId: number; artifactId: number; errorCode: string; recoveryAssessment: string | null; checkedAt: string | null; expectedSha256: string; expectedSizeBytes: number; observedSha256: string | null; observedSizeBytes: number | null; retryEligible: boolean; recommendedAction: string }
type QuarantineDeletionReview = { id: number; executionId: number; quarantineId: number; disposition: string; reason: string; reviewedBy: number; reviewedAt: string }
type QuarantineReviewQueueSummary = { totalPending: number; presentMatch: number; presentMismatch: number; stagedMatch: number; stagedMismatch: number; ambiguousCopies: number; missing: number; unsafePath: number; unavailable: number; unclassified: number }
type QuarantineDeletionRequest = { id: number; quarantineId: number; artifactId: number; evaluationId: number | null; requestedBy: number; requestedAt: string; notBefore: string; status: string; approvedBy: number | null; approvedAt: string | null; cancelledBy: number | null; cancelledAt: string | null; executedAt: string | null; executedExecutionId: number | null }
type QuarantineDeletionExecution = { id: number; deletionRequestId: number; quarantineId: number; artifactId: number; evaluationId: number | null; status: string; verifiedSha256: string; verifiedSizeBytes: number; startedAt: string; lastHeartbeatAt: string | null; completedAt: string | null; executedBy: number; errorCode: string | null; recoveryAssessment: string | null; recoveryCheckedAt: string | null; recoveryObservedSha256: string | null; recoveryObservedSizeBytes: number | null; retryReviewId: number | null; retryOfExecutionId: number | null }
type QuarantineReconciliationStatus = { pendingExecutions: number; staleHeartbeatCandidates: number; oldestPendingHeartbeat: string | null; awaitingManualReview: number; stagedMatch: number; stagedMismatch: number; ambiguousCopies: number; unsafeOrUnavailable: number; originalMatch: number; originalMismatch: number; missingFiles: number; unclassified: number; staleAfterMillis: number; stagedFileInventory: { available: boolean; totalEntries: number; malformedEntries: number; unsafeEntries: number; oldestModifiedAt: string | null; oldestAgeMillis: number } }
type QuarantineReconciliationRun = { id: number; outcome: string; startedAt: string; completedAt: string; durationMs: number; staleCandidates: number; recoveredExecutions: number; skippedExecutions: number; failedExecutions: number; stagedScanned: number; stagedDeleted: number; stagedPreserved: number; stagedCleanupFailures: number; pendingExecutions: number; oldestPendingHeartbeat: string | null; stagedInventoryAvailable: boolean; stagedInventoryEntries: number; stagedInventoryMalformed: number; stagedInventoryUnsafe: number; stagedInventoryOldestAt: string | null; stagedInventoryOldestAgeMillis: number; errorCode: string | null }
type RestoreReport = { artifact: { id: number; status: string; backupKind: string; sha256: string; sizeBytes: number }; restoreExecutions: Array<Omit<RestoreExecution, 'executionId' | 'backupArtifactId' | 'startedBy'> & { id: number; startedBy: number; verificationChecks: RestoreVerificationCheck[]; failureDiagnosis: { category: string; recommendedAction: string; affectedTable?: string | null; mismatchType?: string | null } | null }>; evidenceInterpretation: string }
type OperationalAlert = { id: number; eventType: string; severity: string; status: string; summary: string; firstSeenAt: string; lastSeenAt: string; acknowledgedAt: string | null; acknowledgedBy: number | null; acknowledgementNote: string | null; resolvedAt: string | null; resolvedBy: number | null; resolutionReason: string | null; occurrenceCount: number; assigneeUserId: number | null; assignedAt: string | null; assignmentNote: string | null; slaEscalationCount: number; lastSlaEscalatedAt: string | null }
type OperationalAlertAction = { id: number; alertId: number; actorUserId: number; action: string; note: string; createdAt: string; targetUserId: number | null }
type OperationalAlertAssigneeCandidate = { id: number; username: string; displayName: string }
type OperationalAlertMetrics = { openCount: number; acknowledgedCount: number; criticalCount: number; eventsLast30Days: number; averageAcknowledgementMs: number | null; averageResolutionMs: number | null }
type OperationalAlertAssigneePerformance = {
  userId: number; username: string; displayName: string
  openWorkloadCount: number; acknowledgedWorkloadCount: number
  assignedCount: number; acknowledgedCount: number; resolvedCount: number
  acknowledgementSlaMetCount: number; acknowledgementSlaBreachCount: number
  acknowledgementSlaCompliancePercent: number | null
  resolutionSlaMetCount: number; resolutionSlaBreachCount: number
  resolutionSlaCompliancePercent: number | null
  averageAcknowledgementMs: number | null; averageResolutionMs: number | null
}
type OperationalAlertNotification = { id: number; notificationType: string; title: string; message: string; relatedAlertId: number | null; createdAt: string; readAt: string | null }
type OperationalAlertNotificationInbox = { unreadCount: number; notifications: OperationalAlertNotification[] }
const operationalAlerts = ref<OperationalAlert[]>([])
const operationalAlertMetrics = ref<OperationalAlertMetrics | null>(null)
const operationalAlertPerformance = ref<OperationalAlertAssigneePerformance[]>([])
const operationalAlertPerformanceLoading = ref(false)
const operationalAlertNotificationInbox = ref<OperationalAlertNotificationInbox>({ unreadCount: 0, notifications: [] })
const operationalAlertNotificationLoading = ref(false)
const operationalAlertNotificationBusyId = ref<number | null>(null)
const operationalAlertNotificationError = ref('')
const operationalAlertStatusFilter = ref('ACTIVE')
const operationalAlertSeverityFilter = ref('ALL')
const operationalAlertSearch = ref('')
const filteredOperationalAlerts = computed(() => operationalAlerts.value.filter((item) => {
  const statusMatches = operationalAlertStatusFilter.value === 'ALL'
    || (operationalAlertStatusFilter.value === 'ACTIVE' ? item.status !== 'RESOLVED' : item.status === operationalAlertStatusFilter.value)
  const severityMatches = operationalAlertSeverityFilter.value === 'ALL' || item.severity === operationalAlertSeverityFilter.value
  const query = operationalAlertSearch.value.trim().toLocaleLowerCase()
  const textMatches = !query || [item.eventType, item.summary].some((value) => value.toLocaleLowerCase().includes(query))
  return statusMatches && severityMatches && textMatches
}))
const operationalAlertActions = ref<OperationalAlertAction[]>([])
const operationalAlertLoading = ref(false)
const operationalAlertBusyId = ref<number | null>(null)
const operationalAlertError = ref('')
const operationalAlertMessage = ref('')
const operationalAlertHistoryId = ref<number | null>(null)
const operationalAlertMineOnly = ref(false)
const operationalAlertAssignmentId = ref<number | null>(null)
const operationalAlertAssigneeSearch = ref('')
const operationalAlertAssigneeCandidates = ref<OperationalAlertAssigneeCandidate[]>([])
const operationalAlertSelectedAssigneeId = ref<number | null>(null)
const operationalAlertAssignmentNote = ref('')
const operationalAlertAssigneeLoading = ref(false)
const backupArtifacts = ref<BackupArtifact[]>([])
const backupExecutions = ref<BackupExecution[]>([])
const restoreExecutions = ref<RestoreExecution[]>([])
const restoreReport = ref<RestoreReport | null>(null)
const quarantineDeletionRequests = ref<QuarantineDeletionRequest[]>([])
const quarantinePendingReviews = ref<QuarantinePendingReview[]>([])
const quarantineReviewHistory = ref<QuarantineDeletionReview[]>([])
const quarantineReviewQueueSummary = ref<QuarantineReviewQueueSummary | null>(null)

const quarantineDeletionExecutions = ref<QuarantineDeletionExecution[]>([])
const quarantineReconciliationStatus = ref<QuarantineReconciliationStatus | null>(null)
const quarantineReconciliationRuns = ref<QuarantineReconciliationRun[]>([])
const quarantineObservabilityLoading = ref(false)
const quarantineObservabilityError = ref('')

const retentionPlan = ref<RetentionPlan | null>(null)
const retentionPlanLoading = ref(false)
const retentionMinimumAgeDays = ref(30)
const retentionLatestPerKind = ref(3)
const backupLoading = ref(false)
const backupBusy = ref(false)
const backupError = ref('')
const backupMessage = ref('')
const restoreReportArtifactId = ref<number | null>(null)
const restoreReportLoading = ref(false)
const backupLoaded = ref(false)
const selectedBackupExecutionId = ref<number | null>(null)
const selectedRestoreExecutionId = ref<number | null>(null)
let backupRefreshTimer: ReturnType<typeof window.setInterval> | null = null
const selectedBackupExecution = computed(() => backupExecutions.value.find((item) => item.executionId === selectedBackupExecutionId.value) ?? null)
const selectedRestoreExecution = computed(() => restoreExecutions.value.find((item) => item.executionId === selectedRestoreExecutionId.value) ?? null)

function formatBytes(value: number) {
  if (value < 1024) return value + ' B'
  if (value < 1024 * 1024) return (value / 1024).toFixed(1) + ' KB'
  if (value < 1024 * 1024 * 1024) return (value / (1024 * 1024)).toFixed(1) + ' MB'
  return (value / (1024 * 1024 * 1024)).toFixed(2) + ' GB'
}
function executionStatusLabel(value: string) {
  return ({ RUNNING: '运行中', SUCCEEDED: '成功', FAILED: '失败', PREPARING: '准备中', SNAPSHOTTING: '创建快照', DUMPING: '导出中', FINALIZING: '收尾中', RESTORING: '恢复中', VERIFYING: '验证中', COMPLETED: '已完成' } as Record<string, string>)[value] ?? value
}
async function loadRetentionPlan() {
  if (!Number.isInteger(retentionMinimumAgeDays.value) || retentionMinimumAgeDays.value < 1 || retentionMinimumAgeDays.value > 3650
      || !Number.isInteger(retentionLatestPerKind.value) || retentionLatestPerKind.value < 1 || retentionLatestPerKind.value > 100) {
    backupError.value = '保存天数须为 1–3650，每种类型保留数量须为 1–100。'
    return
  }
  retentionPlanLoading.value = true
  try {
    const query = new URLSearchParams({ minimumAgeDays: String(retentionMinimumAgeDays.value), retainLatestPerKind: String(retentionLatestPerKind.value), limit: '200' })
    const response = await fetch('/api/v1/developer/backup-artifacts/retention-plan?' + query.toString(), {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<RetentionPlan>
    if (!response.ok || !body.success) throw new Error(body.message || '备份保留策略预览读取失败。')
    retentionPlan.value = body.data
  } catch (cause) {
    backupError.value = cause instanceof Error ? cause.message : '备份保留策略预览读取失败。'
  } finally {
    retentionPlanLoading.value = false
  }
}
async function loadOperationalAlertNotifications() {
  if (operationalAlertNotificationLoading.value) return
  operationalAlertNotificationLoading.value = true
  operationalAlertNotificationError.value = ''
  try {
    const response = await fetch('/api/v1/developer/backup-artifacts/operational-alerts/notifications?limit=50', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<OperationalAlertNotificationInbox>
    if (!response.ok || !body.success) throw new Error(body.message || '站内通知读取失败。')
    operationalAlertNotificationInbox.value = body.data
  } catch (cause) {
    operationalAlertNotificationError.value = cause instanceof Error ? cause.message : '站内通知读取失败。'
  } finally {
    operationalAlertNotificationLoading.value = false
  }
}
async function markOperationalAlertNotificationRead(notification: OperationalAlertNotification) {
  if (notification.readAt || operationalAlertNotificationBusyId.value !== null) return
  operationalAlertNotificationBusyId.value = notification.id
  try {
    const headers = await csrfHeaders()
    const response = await fetch(`/api/v1/developer/backup-artifacts/operational-alerts/notifications/${notification.id}/read`, {
      method: 'POST', credentials: 'same-origin', headers,
    })
    const body = await response.json() as ApiEnvelope<boolean>
    if (!response.ok || !body.success) throw new Error(body.message || '通知已读状态更新失败。')
    await loadOperationalAlertNotifications()
  } catch (cause) {
    operationalAlertNotificationError.value = cause instanceof Error ? cause.message : '通知已读状态更新失败。'
  } finally {
    operationalAlertNotificationBusyId.value = null
  }
}
async function markAllOperationalAlertNotificationsRead() {
  if (operationalAlertNotificationBusyId.value !== null || operationalAlertNotificationInbox.value.unreadCount === 0) return
  operationalAlertNotificationBusyId.value = 0
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/developer/backup-artifacts/operational-alerts/notifications/read-all', {
      method: 'POST', credentials: 'same-origin', headers,
    })
    const body = await response.json() as ApiEnvelope<number>
    if (!response.ok || !body.success) throw new Error(body.message || '通知批量已读失败。')
    await loadOperationalAlertNotifications()
  } catch (cause) {
    operationalAlertNotificationError.value = cause instanceof Error ? cause.message : '通知批量已读失败。'
  } finally {
    operationalAlertNotificationBusyId.value = null
  }
}
async function loadOperationalAlerts() {
  operationalAlertLoading.value = true
  operationalAlertError.value = ''
  try {
    const endpoint = operationalAlertMineOnly.value
      ? '/api/v1/developer/backup-artifacts/operational-alerts/mine?limit=100'
      : '/api/v1/developer/backup-artifacts/operational-alerts?limit=100'
    const response = await fetch(endpoint, {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<OperationalAlert[]>
    if (!response.ok || !body.success) throw new Error(body.message || '运维告警读取失败。')
    operationalAlerts.value = body.data
    void loadOperationalAlertNotifications()
    if (!operationalAlertMineOnly.value) {
      try {
        const metricsResponse = await fetch('/api/v1/developer/backup-artifacts/operational-alerts/metrics', {
          credentials: 'same-origin', headers: { Accept: 'application/json' },
        })
        const metricsBody = await metricsResponse.json() as ApiEnvelope<OperationalAlertMetrics>
        if (!metricsResponse.ok || !metricsBody.success) throw new Error(metricsBody.message || '告警统计读取失败。')
        operationalAlertMetrics.value = metricsBody.data
      } catch (metricsCause) {
        operationalAlertMetrics.value = null
        operationalAlertError.value = metricsCause instanceof Error ? metricsCause.message : '告警统计读取失败。'
      }
      operationalAlertPerformanceLoading.value = true
      try {
        const performanceResponse = await fetch('/api/v1/developer/backup-artifacts/operational-alerts/sla-performance?limit=50', {
          credentials: 'same-origin', headers: { Accept: 'application/json' },
        })
        const performanceBody = await performanceResponse.json() as ApiEnvelope<OperationalAlertAssigneePerformance[]>
        if (!performanceResponse.ok || !performanceBody.success) throw new Error(performanceBody.message || '负责人 SLA 统计读取失败。')
        operationalAlertPerformance.value = performanceBody.data
      } catch (performanceCause) {
        operationalAlertPerformance.value = []
        operationalAlertError.value = performanceCause instanceof Error ? performanceCause.message : '负责人 SLA 统计读取失败。'
      } finally {
        operationalAlertPerformanceLoading.value = false
      }
    }
  } catch (cause) {
    operationalAlertError.value = cause instanceof Error ? cause.message : '运维告警暂时不可用。'
  } finally {
    operationalAlertLoading.value = false
  }
}
async function handleOperationalAlert(alert: OperationalAlert, action: 'acknowledge' | 'resolve') {
  if (operationalAlertBusyId.value !== null) return
  const prompt = action === 'acknowledge' ? '确认说明（必填）' : '关闭原因（必填）'
  const note = window.prompt(prompt, action === 'acknowledge' ? '已接手，正在排查' : '')
  if (note === null) return
  if (!note.trim() || note.trim().length > 500) {
    operationalAlertError.value = '处理说明必须为1到500个字符。'
    return
  }
  operationalAlertBusyId.value = alert.id
  operationalAlertError.value = ''
  operationalAlertMessage.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch(`/api/v1/developer/backup-artifacts/operational-alerts/${alert.id}/${action}`, {
      method: 'POST', credentials: 'same-origin', headers, body: JSON.stringify({ note: note.trim() }),
    })
    const body = await response.json() as ApiEnvelope<OperationalAlert>
    if (!response.ok || !body.success) throw new Error(body.message || '告警处置失败。')
    operationalAlertMessage.value = action === 'acknowledge' ? `告警 #${alert.id} 已确认接手。` : `告警 #${alert.id} 已关闭。`
    await loadOperationalAlerts()
    if (operationalAlertHistoryId.value === alert.id) await loadOperationalAlertActions(alert.id)
  } catch (cause) {
    operationalAlertError.value = cause instanceof Error ? cause.message : '告警处置失败。'
  } finally {
    operationalAlertBusyId.value = null
  }
}
async function assignOperationalAlert(alert: OperationalAlert) {
  if (operationalAlertBusyId.value !== null || alert.status === 'RESOLVED') return
  operationalAlertAssignmentId.value = alert.id
  operationalAlertAssigneeSearch.value = ''
  operationalAlertAssigneeCandidates.value = []
  operationalAlertSelectedAssigneeId.value = null
  operationalAlertAssignmentNote.value = ''
  await searchOperationalAlertAssignees()
}
async function searchOperationalAlertAssignees() {
  if (operationalAlertAssigneeLoading.value) return
  operationalAlertAssigneeLoading.value = true
  operationalAlertError.value = ''
  try {
    const query = new URLSearchParams({ limit: '20' })
    if (operationalAlertAssigneeSearch.value.trim()) query.set('keyword', operationalAlertAssigneeSearch.value.trim())
    const response = await fetch('/api/v1/developer/backup-artifacts/operational-alerts/assignees?' + query.toString(), {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<OperationalAlertAssigneeCandidate[]>
    if (!response.ok || !body.success) throw new Error(body.message || '负责人目录读取失败。')
    operationalAlertAssigneeCandidates.value = body.data
    if (!body.data.some(item => item.id === operationalAlertSelectedAssigneeId.value)) {
      operationalAlertSelectedAssigneeId.value = body.data[0]?.id ?? null
    }
  } catch (cause) {
    operationalAlertError.value = cause instanceof Error ? cause.message : '负责人目录读取失败。'
  } finally {
    operationalAlertAssigneeLoading.value = false
  }
}
async function submitOperationalAlertAssignment(alert: OperationalAlert) {
  if (operationalAlertBusyId.value !== null || operationalAlertAssignmentId.value !== alert.id) return
  const targetUserId = operationalAlertSelectedAssigneeId.value
  const note = operationalAlertAssignmentNote.value.trim()
  if (!targetUserId) {
    operationalAlertError.value = '请先搜索并选择一位启用中的负责人。'
    return
  }
  if (!note || note.length > 500) {
    operationalAlertError.value = '分派说明必须为1到500个字符。'
    return
  }
  operationalAlertBusyId.value = alert.id
  operationalAlertError.value = ''
  operationalAlertMessage.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch(`/api/v1/developer/backup-artifacts/operational-alerts/${alert.id}/assign`, {
      method: 'POST', credentials: 'same-origin', headers,
      body: JSON.stringify({ targetUserId, note }),
    })
    const body = await response.json() as ApiEnvelope<OperationalAlert>
    if (!response.ok || !body.success) throw new Error(body.message || '告警分派失败。')
    const selected = operationalAlertAssigneeCandidates.value.find(item => item.id === targetUserId)
    operationalAlertMessage.value = `告警 #${alert.id} 已分派给 ${selected?.displayName ?? selected?.username ?? ('用户 #' + targetUserId)}。`
    operationalAlertAssignmentId.value = null
    await loadOperationalAlerts()
    if (operationalAlertHistoryId.value === alert.id) await loadOperationalAlertActions(alert.id)
  } catch (cause) {
    operationalAlertError.value = cause instanceof Error ? cause.message : '告警分派失败。'
  } finally {
    operationalAlertBusyId.value = null
  }
}
async function loadOperationalAlertActions(alertId: number) {
  operationalAlertError.value = ''
  operationalAlertHistoryId.value = alertId
  try {
    const response = await fetch(`/api/v1/developer/backup-artifacts/operational-alerts/${alertId}/actions?limit=100`, {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<OperationalAlertAction[]>
    if (!response.ok || !body.success) throw new Error(body.message || '告警处理历史读取失败。')
    operationalAlertActions.value = body.data
  } catch (cause) {
    operationalAlertActions.value = []
    operationalAlertError.value = cause instanceof Error ? cause.message : '告警处理历史读取失败。'
  }
}
function operationalAlertStatusLabel(value: string) {
  return ({ OPEN: '待处理', ACKNOWLEDGED: '已接手', RESOLVED: '已关闭' } as Record<string, string>)[value] ?? value
}
function operationalAlertSeverityLabel(value: string) {
  return ({ INFO: '提示', WARNING: '警告', CRITICAL: '严重' } as Record<string, string>)[value] ?? value
}
function operationalAlertActionLabel(value: string) {
  return ({ ACKNOWLEDGED: '确认接手', RESOLVED: '手动关闭', ASSIGNED: '指派负责人', REASSIGNED: '转交负责人' } as Record<string, string>)[value] ?? value
}
function operationalAlertPercent(value: number | null) {
  return value === null || !Number.isFinite(value) ? '暂无数据' : value.toFixed(1) + '%'
}
function operationalAlertDuration(value: number | null) {
  if (value === null || !Number.isFinite(value)) return '暂无数据'
  if (value < 1000) return Math.round(value) + ' 毫秒'
  if (value < 60000) return (value / 1000).toFixed(1) + ' 秒'
  return (value / 60000).toFixed(1) + ' 分钟'
}
async function loadBackupWorkspace() {
  backupLoading.value = true
  backupError.value = ''
  try {
    const [artifactResponse, executionResponse, restoreResponse, retentionResponse] = await Promise.all([
      fetch('/api/v1/developer/backup-artifacts?limit=100', { credentials: 'same-origin', headers: { Accept: 'application/json' } }),
      fetch('/api/v1/developer/backup-artifacts/executions?limit=50', { credentials: 'same-origin', headers: { Accept: 'application/json' } }),
      fetch('/api/v1/developer/backup-artifacts/restores?limit=50', { credentials: 'same-origin', headers: { Accept: 'application/json' } }),
      fetch('/api/v1/developer/backup-artifacts/retention-plan?' + new URLSearchParams({ minimumAgeDays: String(retentionMinimumAgeDays.value), retainLatestPerKind: String(retentionLatestPerKind.value), limit: '200' }).toString(), { credentials: 'same-origin', headers: { Accept: 'application/json' } }),
    ])
    const [artifactBody, executionBody, restoreBody, retentionBody] = await Promise.all([
      artifactResponse.json() as Promise<ApiEnvelope<BackupArtifact[]>>,
      executionResponse.json() as Promise<ApiEnvelope<BackupExecution[]>>,
      restoreResponse.json() as Promise<ApiEnvelope<RestoreExecution[]>>,
      retentionResponse.json() as Promise<ApiEnvelope<RetentionPlan>>,
    ])
    if (!artifactResponse.ok || !artifactBody.success) throw new Error(artifactBody.message || '备份目录读取失败。')
    if (!executionResponse.ok || !executionBody.success) throw new Error(executionBody.message || '备份执行历史读取失败。')
    if (!restoreResponse.ok || !restoreBody.success) throw new Error(restoreBody.message || '恢复执行历史读取失败。')
    if (!retentionResponse.ok || !retentionBody.success) throw new Error(retentionBody.message || '备份保留策略预览读取失败。')
    backupArtifacts.value = artifactBody.data
    backupExecutions.value = executionBody.data
    restoreExecutions.value = restoreBody.data
    retentionPlan.value = retentionBody.data
    backupLoaded.value = true
  } catch (cause) {
    backupError.value = cause instanceof Error ? cause.message : '备份与恢复信息暂时不可用。'
  } finally {
    backupLoading.value = false
  }
}
async function createDatabaseBackup() {
  if (backupBusy.value) return
  if (!window.confirm('将开始执行 PostgreSQL 完整备份。该操作会创建新的备份文件并写入审计记录，确定继续吗？')) return
  backupBusy.value = true
  backupError.value = ''
  backupMessage.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/developer/backup-artifacts/database/full', {
      method: 'POST', credentials: 'same-origin', headers, body: '{}',
    })
    const body = await response.json() as ApiEnvelope<{ executionId: number; status: string }>
    if (!response.ok || !body.success) throw new Error(body.message || '完整备份启动失败。')
    backupMessage.value = '备份执行已提交，任务编号 #' + body.data.executionId + '。可在执行历史中查看进度。'
    await loadBackupWorkspace()
  } catch (cause) {
    backupError.value = cause instanceof Error ? cause.message : '完整备份启动失败。'
  } finally {
    backupBusy.value = false
  }
}
async function startIsolatedRestore(artifact: BackupArtifact) {
  if (backupBusy.value) return
  if (!window.confirm('将对备份 #' + artifact.id + ' 执行隔离恢复。系统会创建专用 duno_restore_ 目标数据库，不会覆盖当前业务数据库。确定继续吗？')) return
  backupBusy.value = true
  backupError.value = ''
  backupMessage.value = ''
  try {
    const headers = await csrfHeaders()
    const response = await fetch('/api/v1/developer/backup-artifacts/' + artifact.id + '/restore', {
      method: 'POST', credentials: 'same-origin', headers,
    })
    const body = await response.json() as ApiEnvelope<{ executionId: number; status: string }>
    if (!response.ok || !body.success) throw new Error(body.message || '隔离恢复启动失败。')
    backupMessage.value = '隔离恢复任务已提交，任务编号 #' + body.data.executionId + '。'
    await loadBackupWorkspace()
  } catch (cause) {
    backupError.value = cause instanceof Error ? cause.message : '隔离恢复启动失败。'
  } finally {
    backupBusy.value = false
  }
}
async function loadQuarantineDeletionObservability() {
  if (quarantineObservabilityLoading.value) return
  quarantineObservabilityLoading.value = true
  quarantineObservabilityError.value = ''
  const endpoints = [
    ['/quarantine-deletion-reconciliation/status', 'status'],
    ['/quarantine-deletion-reconciliation/runs?limit=20', 'runs'],
    ['/quarantine-deletion-executions?limit=50', 'executions'],
    ['/quarantine-deletion-requests?limit=50', 'requests'],
    ['/quarantine-deletion-reviews/pending?limit=50', 'pendingReviews'],
    ['/quarantine-deletion-reviews/pending/summary', 'reviewSummary'],
    ['/quarantine-deletion-reviews?limit=50', 'reviewHistory'],
  ] as const
  const results = await Promise.allSettled(endpoints.map(async ([path]) => {
    const response = await fetch('/api/v1/developer/backup-artifacts' + path, {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<unknown>
    if (!response.ok || !body.success) throw new Error(body.message || path + '读取失败（HTTP ' + response.status + '）')
    return body.data
  }))
  const errors: string[] = []
  results.forEach((result, index) => {
    if (result.status === 'rejected') {
      errors.push(endpoints[index][0] + '：' + (result.reason instanceof Error ? result.reason.message : '读取失败'))
      return
    }
    switch (endpoints[index][1]) {
      case 'status': quarantineReconciliationStatus.value = result.value as QuarantineReconciliationStatus; break
      case 'runs': quarantineReconciliationRuns.value = result.value as QuarantineReconciliationRun[]; break
      case 'executions': quarantineDeletionExecutions.value = result.value as QuarantineDeletionExecution[]; break
      case 'requests': quarantineDeletionRequests.value = result.value as QuarantineDeletionRequest[]; break
      case 'pendingReviews': quarantinePendingReviews.value = result.value as QuarantinePendingReview[]; break
      case 'reviewSummary': quarantineReviewQueueSummary.value = result.value as QuarantineReviewQueueSummary; break
      case 'reviewHistory': quarantineReviewHistory.value = result.value as QuarantineDeletionReview[]; break
    }
  })
  quarantineObservabilityError.value = errors.join('；')
  quarantineObservabilityLoading.value = false
}

async function loadRestoreReport(artifactId: number) {
  restoreReportArtifactId.value = artifactId
  restoreReportLoading.value = true
  backupError.value = ''
  try {
    const response = await fetch('/api/v1/developer/backup-artifacts/' + artifactId + '/restore-report?limit=20', {
      credentials: 'same-origin', headers: { Accept: 'application/json' },
    })
    const body = await response.json() as ApiEnvelope<RestoreReport>
    if (!response.ok || !body.success) throw new Error(body.message || '恢复报告读取失败。')
    restoreReport.value = body.data
  } catch (cause) {
    restoreReport.value = null
    backupError.value = cause instanceof Error ? cause.message : '恢复报告读取失败。'
  } finally {
    restoreReportLoading.value = false
  }
}

function formatAuditDetail(value: string | null) {
  if (!value) return '无附加详情'
  try { return JSON.stringify(JSON.parse(value), null, 2) } catch { return value }
}

function statusLabel(value: string) {
  return ({ ACTIVE: '正常', DISABLED: '已停用', LOCKED: '已锁定', PENDING: '待启用' } as Record<string, string>)[value] ?? value
}
function formatDate(value: string | null) {
  if (!value) return '从未登录'
  return new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' }).format(new Date(value))
}
onMounted(() => {
  window.addEventListener('popstate', handleLocationChange)
  if (!setupTokenFromUrl.value) void checkSession()
})

watch(activeSection, (section) => {
  if (section === 'identity') { if (!loaded.value) void loadUsers(); if (!organizationLoaded.value) void loadOrganization() }
  if (section === 'security') {
    if (securityTab.value === 'roles' && !roleCatalogLoaded.value) void loadRoles()
    if (securityTab.value === 'mfa' && !mfaStatus.value) void loadMfaStatus()
    if (securityTab.value === 'sessions' && userSessions.value.length === 0) void loadUserSessions()
  }
  if (section === 'developer' && !dataModelLoaded.value) void loadDataModels()
  if (backupRefreshTimer !== null) { window.clearInterval(backupRefreshTimer); backupRefreshTimer = null }
  if (section === 'backups') {
    if (!backupLoaded.value) void loadBackupWorkspace()
    void loadOperationalAlerts()
    void loadQuarantineDeletionObservability()
    backupRefreshTimer = window.setInterval(() => {
      if (!backupLoading.value && !backupBusy.value) void loadBackupWorkspace()
      if (!operationalAlertLoading.value && operationalAlertBusyId.value === null) void loadOperationalAlerts()
      if (!quarantineObservabilityLoading.value) void loadQuarantineDeletionObservability()
    }, 15000)
  }
  if (section === 'audit' && !auditLoaded.value) void loadAuditEvents()
})
onUnmounted(() => {
  window.removeEventListener('popstate', handleLocationChange)
  if (backupRefreshTimer !== null) window.clearInterval(backupRefreshTimer)
})

watch(securityTab, (tab) => {
  if (activeSection.value === 'security' && tab === 'mfa') void loadMfaStatus()
  if (activeSection.value === 'security' && tab === 'sessions') void loadUserSessions()
})
</script>

<template>
  <div v-if="setupTokenFromUrl" class="activation-shell">
    <section class="activation-card">
      <div class="brand-mark activation-mark">盾</div>
      <span class="detail-kicker">ACCOUNT ACTIVATION</span>
      <h1>设置你的登录密码</h1>
      <p>请设置一个至少12位的密码。此初始化链接仅能使用一次，并将在24小时后失效。</p>
      <form class="activation-form" @submit.prevent="activateAccount">
        <label>新密码<input v-model="activationPassword" type="password" minlength="12" maxlength="128" autocomplete="new-password" required></label>
        <label>确认新密码<input v-model="activationConfirm" type="password" minlength="12" maxlength="128" autocomplete="new-password" required></label>
        <div v-if="activationError" class="detail-error" role="alert">{{ activationError }}</div>
        <div v-if="activationMessage" class="action-success" role="status">{{ activationMessage }}</div>
        <button class="primary-button" type="submit" :disabled="activationLoading">{{ activationLoading ? '正在启用…' : '设置密码并启用账号' }}</button>
      </form>
    </section>
  </div>
  <div v-else-if="authStatus !== 'authenticated'" class="activation-shell">
    <section class="activation-card login-card">
      <div class="brand-mark activation-mark">盾</div>
      <span class="detail-kicker">DUNO SECURE SIGN-IN</span>
      <h1>{{ loginStage === 'credentials' ? '登录 Duno' : '完成二次验证' }}</h1>
      <p v-if="loginStage === 'credentials'">使用你的工作账号登录。已启用多因素认证的账号会在密码验证后进入第二步。</p>
      <p v-else>请打开身份验证器输入当前 6 位验证码，或输入 32 位一次性恢复码。</p>
      <div v-if="authStatus === 'checking'" class="login-loading" role="status">正在检查登录状态…</div>
      <form v-else-if="loginStage === 'credentials'" class="activation-form" @submit.prevent="signIn">
        <label>用户名<input v-model="loginUsername" maxlength="120" autocomplete="username" required autofocus></label>
        <label>密码<input v-model="loginPassword" type="password" maxlength="256" autocomplete="current-password" required></label>
        <div v-if="loginError" class="detail-error" role="alert">{{ loginError }}</div>
        <button class="primary-button" type="submit" :disabled="loginLoading">{{ loginLoading ? '正在验证…' : '登录' }}</button>
      </form>
      <form v-else class="activation-form" @submit.prevent="completeMfaLogin">
        <div v-if="loginMessage" class="login-message" role="status">{{ loginMessage }}</div>
        <label>动态验证码 / 恢复码<input v-model="loginCode" type="text" inputmode="text" maxlength="32" autocomplete="one-time-code" required autofocus placeholder="6位验证码或恢复码"></label>
        <div v-if="loginError" class="detail-error" role="alert">{{ loginError }}</div>
        <button class="primary-button" type="submit" :disabled="loginLoading">{{ loginLoading ? '正在验证…' : '验证并登录' }}</button>
        <button class="text-button login-back" type="button" :disabled="loginLoading" @click="restartLogin">返回登录</button>
      </form>
    </section>
  </div>
  <div v-else class="shell">
    <aside class="sidebar">
      <a class="brand" href="#" aria-label="Duno 首页" @click.prevent="activeSection = 'overview'">
        <span class="brand-mark">盾</span>
        <span><strong>Duno</strong><small>盾诺 · 安全应用基座</small></span>
      </a>
      <div class="nav-caption">工作空间</div>
      <nav aria-label="主导航">
        <button v-for="item in sections" :key="item.id" class="nav-item"
          :class="{ active: activeSection === item.id }" :style="{ paddingLeft: item.parentId ? '2rem' : '1rem' }" type="button" @click="navigateToMenu(item)">
          <span class="nav-icon">{{ item.icon }}</span>{{ item.label }}
        </button>
      </nav>
      <div class="sidebar-bottom"><span class="status-dot"></span><span>安全服务端 · 会话认证</span></div>
    </aside>

    <main class="main">
      <header class="topbar">
        <div class="breadcrumb">Duno <span>/</span> {{ title }}</div>
        <div class="profile"><span class="avatar">D</span><span>管理工作台</span></div>
      </header>
      <section class="content">
        <div class="eyebrow">SECURE APPLICATION FOUNDATION</div>
        <h1>{{ title }}</h1>
        <p class="lead">让安全能力成为默认能力，让复杂管理保持清晰简单。</p>

        <template v-if="activeComponent === 'overview'">
          <div class="welcome-card">
            <div>
              <div class="welcome-label">欢迎使用 Duno 盾诺</div>
              <h2>安全、清晰、可验证。</h2>
              <p>这里是企业安全管理的统一入口。身份与组织服务端已具备用户、角色、部门、岗位管理能力，用户目录现已开始接入真实 API。</p>
              <button class="welcome-action" type="button" @click="navigateToComponent('identity')">进入身份管理 <span>→</span></button>
            </div>
            <div class="shield-art" aria-hidden="true"><span>盾</span></div>
          </div>
          <div class="section-heading"><div><h2>建设进度</h2><p>当前工程阶段的真实交付状态</p></div><span class="phase">BOOTSTRAP · 0.1.0</span></div>
          <div class="progress-grid">
            <article class="progress-card"><span class="card-icon">⌘</span><strong>工程基座</strong><span class="card-state done">已建立</span><p>Maven 多模块与 Spring Boot 服务入口</p></article>
            <article class="progress-card"><span class="card-icon">▤</span><strong>数据底座</strong><span class="card-state done">迁移校验通过</span><p>PostgreSQL 与 Flyway 数据库迁移</p></article>
            <article class="progress-card"><span class="card-icon">♙</span><strong>身份与组织 API</strong><span class="card-state done">服务端已交付</span><p>用户、角色、部门、岗位查询与管理接口</p></article>
            <article class="progress-card"><span class="card-icon">≋</span><strong>审计与核验</strong><span class="card-state working">持续建设</span><p>审计事件查询已具备基础接口，防篡改链与独立核验待完善</p></article>
          </div>
        </template>

        <template v-else-if="activeComponent === 'identity'">
          <div class="page-toolbar">
            <div><h2>用户目录</h2><p>查询用户身份、组织归属与账号状态。敏感凭据不会通过此接口返回。</p></div>
            <div class="toolbar-actions"><button class="primary-button" type="button" :disabled="loading" @click="loadUsers">刷新列表</button><button v-if="canManageUsers" class="primary-button" type="button" @click="showCreateUser">新建用户</button></div>
          </div>
          <div class="identity-tabs" role="tablist" aria-label="身份与组织管理">
            <button v-if="canReadUsers" type="button" role="tab" :aria-selected="identityTab === 'users'" :class="{ active: identityTab === 'users' }" @click="identityTab = 'users'">用户</button>
            <button v-if="canReadDepartments" type="button" role="tab" :aria-selected="identityTab === 'departments'" :class="{ active: identityTab === 'departments' }" @click="identityTab = 'departments'; if (!organizationLoaded) loadOrganization()">部门</button>
            <button v-if="canReadPositions" type="button" role="tab" :aria-selected="identityTab === 'positions'" :class="{ active: identityTab === 'positions' }" @click="identityTab = 'positions'; if (!organizationLoaded) loadOrganization()">岗位</button>
          </div>
          <template v-if="identityTab === 'users' && canReadUsers">
          <div class="filter-panel">
            <label class="search-field"><span>搜索用户</span><input v-model="keyword" maxlength="100" placeholder="输入用户名或姓名" @keyup.enter="searchUsers"></label>
            <label class="filter-field"><span>账号状态</span><select v-model="status"><option value="">全部状态</option><option value="ACTIVE">正常</option><option value="DISABLED">已停用</option><option value="LOCKED">已锁定</option><option value="PENDING">待启用</option></select></label>
            <button class="primary-button" type="button" :disabled="loading" @click="searchUsers">查询</button>
            <button class="text-button" type="button" @click="keyword = ''; status = ''; searchUsers()">重置</button>
          </div>


          <div v-if="createUserOpen" class="detail-backdrop" @click.self="createUserOpen = false">
            <section class="detail-panel create-user-panel" role="dialog" aria-modal="true" aria-labelledby="create-user-title">
              <div class="detail-header"><div><span class="detail-kicker">NEW ACCOUNT</span><h2 id="create-user-title">创建用户</h2></div><button class="close-button" type="button" aria-label="关闭" @click="createUserOpen = false">×</button></div>
              <form class="user-create-form" @submit.prevent="createUser">
                <label>登录用户名<input v-model="newUsername" maxlength="64" autocomplete="off" required placeholder="例如：zhangsan"></label>
                <label>显示姓名<input v-model="newDisplayName" maxlength="128" required placeholder="请输入真实姓名或员工姓名"></label>
                <div v-if="setupLink" class="setup-link-panel"><strong>一次性初始化链接</strong><p>请通过受控渠道交付给用户。链接24小时有效，成功设置密码后立即失效。关闭此窗口后将不再显示。</p><input :value="setupLink" readonly aria-label="一次性初始化链接"><button class="primary-button" type="button" @click="copySetupLink">{{ setupTokenCopied ? '已复制' : '复制初始化链接' }}</button></div>
                <label>所属部门<select v-model="newDepartmentId"><option value="">暂不分配部门</option><option v-for="department in departments.filter(item => item.status === 'ACTIVE')" :key="department.id" :value="String(department.id)">{{ department.departmentName }}</option></select></label>
                <p class="form-hint">新账号将以“待启用”状态创建，不会自动获得任何角色或权限。用户通过一次性链接自行设置密码。</p>
                <div v-if="createUserError" class="detail-error" role="alert">{{ createUserError }}</div>
                <div class="form-actions"><button type="button" class="text-button" @click="createUserOpen = false; setupLink = ''">{{ setupLink ? '关闭' : '取消' }}</button><button v-if="!setupLink" class="primary-button" type="submit" :disabled="createUserLoading">{{ createUserLoading ? '正在创建…' : '创建用户' }}</button></div>
              </form>
            </section>
          </div>

          <div v-if="error" class="feedback error-feedback" role="alert">
            <strong>暂时无法加载用户目录</strong><p>{{ error }}</p>
            <small v-if="traceId">追踪编号：{{ traceId }}</small>
            <button class="text-button" type="button" @click="loadUsers">重试</button>
          </div>
          <div v-else class="table-panel">
            <div class="table-meta"><span>用户列表</span><span>{{ loading ? '正在加载…' : `共 ${total} 位用户` }}</span></div>
            <div class="table-scroll">
              <table>
                <thead><tr><th>用户</th><th>所属部门</th><th>角色</th><th>账号状态</th><th>最近登录</th></tr></thead>
                <tbody>
                  <tr v-for="user in users" :key="user.id">
                    <td><button class="user-open" type="button" @click="openUser(user)"><span class="user-avatar">{{ (user.displayName || user.username).slice(0, 1).toUpperCase() }}</span><span><strong>{{ user.displayName || '未设置姓名' }}</strong><small>{{ user.username }} · #{{ user.id }}</small></span></button></td>
                    <td>{{ user.departmentName || '未分配部门' }}</td>
                    <td><div class="tag-list"><span v-for="role in user.roleCodes" :key="role" class="tag">{{ role }}</span><span v-if="!user.roleCodes.length" class="muted">未分配</span></div></td>
                    <td><span class="user-status" :class="user.status.toLowerCase()">{{ statusLabel(user.status) }}</span></td>
                    <td class="date-cell">{{ formatDate(user.lastLoginAt) }}</td>
                  </tr>
                  <tr v-if="!loading && users.length === 0"><td colspan="5" class="empty-state"><strong>没有找到匹配的用户</strong><span>试试调整关键词或状态筛选条件。</span></td></tr>
                  <tr v-if="loading && users.length === 0"><td colspan="5" class="empty-state">正在读取用户数据…</td></tr>
                </tbody>
              </table>
            </div>
            <div class="pagination"><span>第 {{ page + 1 }} / {{ pageCount }} 页</span><div><button type="button" :disabled="page === 0 || loading" @click="changePage(page - 1)">上一页</button><button type="button" :disabled="page + 1 >= pageCount || loading" @click="changePage(page + 1)">下一页</button></div></div>
          </div>
          <p class="security-note">点击用户姓名查看详情。账号启停操作由服务端权限控制，并写入安全审计记录。</p>
          <div v-if="detailLoading || detailError || selectedUser" class="detail-backdrop" @click.self="selectedUser = null; detailError = ''">
            <section class="detail-panel" role="dialog" aria-modal="true" aria-labelledby="detail-title">
              <div class="detail-header"><div><span class="detail-kicker">USER PROFILE</span><h2 id="detail-title">用户详情</h2></div><button class="close-button" type="button" aria-label="关闭" @click="selectedUser = null; detailError = ''">×</button></div>
              <div v-if="detailLoading" class="detail-loading">正在读取用户信息…</div>
              <div v-else-if="detailError" class="detail-error" role="alert">{{ detailError }}</div>
              <template v-else-if="selectedUser">
                <div class="detail-identity"><span class="detail-avatar">{{ (selectedUser.displayName || selectedUser.username).slice(0, 1).toUpperCase() }}</span><div><strong>{{ selectedUser.displayName || '未设置姓名' }}</strong><small>{{ selectedUser.username }} · #{{ selectedUser.id }}</small></div><span class="user-status" :class="selectedUser.status.toLowerCase()">{{ statusLabel(selectedUser.status) }}</span></div>
                <div v-if="canManageUsers" class="profile-edit-row"><label>显示姓名<input v-model="profileName" maxlength="128" aria-label="编辑显示姓名"></label><button class="permission-action grant" type="button" :disabled="profileSaving || !profileName.trim()" @click="saveUserProfile">{{ profileSaving ? '保存中…' : '保存资料' }}</button></div>
                <div class="detail-grid"><div><span>所属部门</span><strong>{{ selectedUser.departmentName || '未分配部门' }}</strong></div><div><span>最近登录</span><strong>{{ formatDate(selectedUser.lastLoginAt) }}</strong></div><div><span>角色</span><strong>{{ selectedUser.roleCodes.join('、') || '未分配' }}</strong></div><div><span>岗位</span><strong>{{ selectedUser.positionCodes.join('、') || '未分配' }}</strong></div></div>

                <div v-if="canManageUsers" class="assignment-section">
                  <div class="assignment-title"><strong>部门调整</strong><span>仅可调整到启用部门，变更会触发策略版本更新</span></div>
                  <div class="assignment-controls">
                    <select v-model="departmentToAssign" aria-label="选择用户所属部门">
                      <option value="">选择目标部门…</option>
                      <option v-for="department in departments.filter(item => item.status === 'ACTIVE' && item.id !== selectedUser?.departmentId)" :key="department.id" :value="String(department.id)">{{ department.departmentName }}（{{ department.departmentCode }}）</option>
                    </select>
                    <button class="permission-action grant" type="button" :disabled="!departmentToAssign || assignmentLoading" @click="changeUserDepartment">调整</button>
                  </div>
                </div>
                <div v-if="canManageUsers" class="assignment-section">
                  <div class="assignment-title"><strong>角色分配</strong><span>仅可新增启用的普通角色；已停用角色仍可撤销，三员角色受保护</span></div>
                  <div class="assignment-controls">
                    <select v-model="roleToAssign" aria-label="选择要分配的角色">
                      <option value="">选择角色…</option>
                      <option v-for="role in roles.filter(item => !item.privileged && item.status === 'ACTIVE' && !selectedUser?.roleCodes.includes(item.roleCode))" :key="role.roleCode" :value="role.roleCode">{{ role.roleName }}（{{ role.roleCode }}）</option>
                    </select>
                    <button class="permission-action grant" type="button" :disabled="!roleToAssign || assignmentLoading" @click="changeUserAssignment('roles', true)">分配</button>
                  </div>
                  <div class="assignment-chips"><span v-for="code in (selectedUser?.roleCodes ?? [])" :key="code" class="assignment-chip" :class="{ 'assignment-chip-disabled': roles.find(item => item.roleCode === code)?.status === 'DISABLED' }"><span>{{ roles.find(item => item.roleCode === code)?.roleName || code }}<small v-if="roles.find(item => item.roleCode === code)?.status === 'DISABLED'">已停用</small></span><button type="button" :disabled="assignmentLoading" :aria-label="`撤销角色 ${code}`" @click="roleToAssign = code; changeUserAssignment('roles', false)">×</button></span><span v-if="!(selectedUser?.roleCodes?.length)" class="muted">尚未分配普通角色</span></div>
                </div>
                <div v-if="canManageUsers" class="assignment-section">
                  <div class="assignment-title"><strong>岗位分配</strong><span>岗位必须属于用户当前部门</span></div>
                  <div class="assignment-controls">
                    <select v-model="positionToAssign" aria-label="选择要分配的岗位">
                      <option value="">选择岗位…</option>
                      <option v-for="position in positions.filter(item => item.status === 'ACTIVE' && item.departmentId === selectedUser?.departmentId && !selectedUser?.positionCodes.includes(item.positionCode))" :key="position.positionCode" :value="position.positionCode">{{ position.positionName }}（{{ position.positionCode }}）</option>
                    </select>
                    <button class="permission-action grant" type="button" :disabled="!positionToAssign || assignmentLoading" @click="changeUserAssignment('positions', true)">分配</button>
                  </div>
                  <div class="assignment-chips"><span v-for="code in (selectedUser?.positionCodes ?? [])" :key="code" class="assignment-chip">{{ code }} <button type="button" :disabled="assignmentLoading" :aria-label="`撤销岗位 ${code}`" @click="positionToAssign = code; changeUserAssignment('positions', false)">×</button></span><span v-if="!(selectedUser?.positionCodes?.length)" class="muted">尚未分配岗位</span></div>
                </div>

                <div v-if="setupLink" class="setup-link-panel"><strong>一次性初始化链接</strong><p>请通过受控渠道交付给用户。链接24小时有效，成功设置密码后立即失效。关闭此窗口后将不再显示。</p><input :value="setupLink" readonly aria-label="一次性初始化链接"><button class="primary-button" type="button" @click="copySetupLink">{{ setupTokenCopied ? '已复制' : '复制初始化链接' }}</button></div>
                <div v-if="actionMessage" class="action-success" role="status">{{ actionMessage }}</div>
                <div class="detail-footer"><span>状态变更将由服务端校验并记录审计</span><button v-if="canManageUsers && selectedUser.status === 'PENDING'" class="permission-action grant" type="button" :disabled="setupTokenLoading" @click="reissueSetupLink">{{ setupTokenLoading ? '签发中…' : '重新签发初始化链接' }}</button><button v-if="canUnlockUsers && selectedUser.status === 'ACTIVE'" class="permission-action grant" type="button" :disabled="loginUnlockLoading" @click="unlockUserLogin">{{ loginUnlockLoading ? '处理中…' : '解除登录临时锁定' }}</button><button v-if="canManageUsers && (selectedUser.status === 'ACTIVE' || selectedUser.status === 'DISABLED')" class="danger-button" :class="{ enable: selectedUser.status === 'DISABLED' }" type="button" :disabled="mutationLoading" @click="changeUserStatus">{{ mutationLoading ? '处理中…' : selectedUser.status === 'ACTIVE' ? '停用账号' : '启用账号' }}</button><span v-else class="muted">该状态暂不支持在此处直接切换</span></div>
              </template>
            </section>
          </div>
          </template>
          <template v-else-if="identityTab === 'users'"><div class="feedback">当前账户没有可查看的身份目录权限。</div></template>
          <template v-else-if="identityTab === 'departments'">
            <div class="page-toolbar"><div><h2>部门目录</h2><p>维护组织层级。存在成员或启用子部门时，部门不能停用。</p></div><button v-if="canManageDepartments" class="primary-button" type="button" :disabled="organizationLoading" @click="createDepartment">新建部门</button></div>
            <div v-if="organizationError" class="feedback error-feedback" role="alert"><strong>部门操作未完成</strong><p>{{ organizationError }}</p></div>
            <div v-if="organizationMessage" class="action-success" role="status">{{ organizationMessage }}</div>
            <div class="table-panel"><div class="table-meta"><span>部门列表</span><span>{{ organizationLoading ? '正在加载…' : `共 ${departments.length} 个部门` }}</span></div>
              <div class="table-scroll"><table><thead><tr><th>部门</th><th>上级部门</th><th>成员数</th><th>状态</th><th>操作</th></tr></thead><tbody>
                <tr v-for="department in departments" :key="department.id"><td><strong>{{ department.departmentName }}</strong><div class="muted">{{ department.departmentCode }} · #{{ department.id }}</div></td><td>{{ department.parentName || '顶级部门' }}</td><td>{{ department.userCount }}</td><td><span class="user-status" :class="department.status.toLowerCase()">{{ department.status === 'ACTIVE' ? '启用' : '已停用' }}</span></td><td><button v-if="canManageDepartments" class="text-button" type="button" @click="editDepartment(department)">编辑</button><button v-if="canManageDepartments" class="text-button danger-text" type="button" :disabled="department.status !== 'ACTIVE'" @click="disableDepartment(department)">停用</button></td></tr>
                <tr v-if="!departments.length"><td colspan="5" class="empty-state">暂无部门，请创建第一个部门。</td></tr>
              </tbody></table></div></div>
          </template>
          <template v-else-if="identityTab === 'positions'">
            <div class="page-toolbar"><div><h2>岗位目录</h2><p>岗位归属于部门。仍有人员任职的岗位不能停用。</p></div><button v-if="canManagePositions" class="primary-button" type="button" :disabled="organizationLoading" @click="createPosition">新建岗位</button></div>
            <div v-if="organizationError" class="feedback error-feedback" role="alert"><strong>岗位操作未完成</strong><p>{{ organizationError }}</p></div>
            <div v-if="organizationMessage" class="action-success" role="status">{{ organizationMessage }}</div>
            <div class="table-panel"><div class="table-meta"><span>岗位列表</span><span>{{ organizationLoading ? '正在加载…' : `共 ${positions.length} 个岗位` }}</span></div>
              <div class="table-scroll"><table><thead><tr><th>岗位</th><th>所属部门</th><th>任职人数</th><th>状态</th><th>操作</th></tr></thead><tbody>
                <tr v-for="position in positions" :key="position.id"><td><strong>{{ position.positionName }}</strong><div class="muted">{{ position.positionCode }} · #{{ position.id }}</div></td><td>{{ position.departmentName }}</td><td>{{ position.userCount }}</td><td><span class="user-status" :class="position.status.toLowerCase()">{{ position.status === 'ACTIVE' ? '启用' : '已停用' }}</span></td><td><button v-if="canManagePositions" class="text-button" type="button" @click="editPosition(position)">编辑</button><button v-if="canManagePositions" class="text-button danger-text" type="button" :disabled="position.status !== 'ACTIVE'" @click="disablePosition(position)">停用</button></td></tr>
                <tr v-if="!positions.length"><td colspan="5" class="empty-state">暂无岗位，请创建第一个岗位。</td></tr>
              </tbody></table></div></div>
          </template>
        </template>

        <template v-else-if="activeComponent === 'security'">
          <div class="security-tabs" role="tablist" aria-label="安全中心功能">
            <button v-if="canReadRoles" type="button" role="tab" :aria-selected="securityTab === 'roles'" :class="{ active: securityTab === 'roles' }" @click="securityTab = 'roles'">角色与权限</button>
            <button v-if="canReadMenus" type="button" role="tab" :aria-selected="securityTab === 'menus'" :class="{ active: securityTab === 'menus' }" @click="securityTab = 'menus'; loadMenuCatalog()">菜单管理</button>
            <button v-if="canReadMenus" type="button" role="tab" :aria-selected="securityTab === 'pages'" :class="{ active: securityTab === 'pages' }" @click="securityTab = 'pages'; loadPageRegistry()">页面注册</button>
            <button type="button" role="tab" :aria-selected="securityTab === 'mfa'" :class="{ active: securityTab === 'mfa' }" @click="securityTab = 'mfa'">多因素认证</button>
            <button type="button" role="tab" :aria-selected="securityTab === 'sessions'" :class="{ active: securityTab === 'sessions' }" @click="securityTab = 'sessions'">登录会话</button>
          </div>
          <template v-if="securityTab === 'roles' && canReadRoles">
            <div class="page-toolbar">
              <div><h2>角色与权限</h2><p>按角色查看授权关系，变更实时生效并写入安全审计。三员角色受到额外保护。</p></div>
              <button class="primary-button" type="button" :disabled="roleLoading" @click="loadRoles">{{ roleLoading ? '正在加载…' : '刷新目录' }}</button>
            </div>
            <div v-if="roleError" class="feedback error-feedback" role="alert"><strong>角色工作台暂不可用</strong><p>{{ roleError }}</p><button class="text-button" type="button" @click="loadRoles">重试</button></div>
            <div v-else class="role-workspace">
              <section class="role-list-panel">
                <div class="table-meta"><span>角色目录</span><span>{{ roles.length }} 个角色</span></div>
                <button v-for="role in roles" :key="role.roleCode" class="role-item" :class="{ selected: selectedRole?.role.roleCode === role.roleCode }" type="button" @click="loadRoleDetail(role.roleCode)">
                  <span class="role-symbol">{{ role.privileged ? '盾' : '职' }}</span>
                  <span class="role-copy"><strong>{{ role.roleName }}</strong><small>{{ role.roleCode }}</small></span>
                  <span class="role-count">{{ role.permissionCount }} 项 · {{ role.status === 'ACTIVE' ? '已启用' : '已停用' }}</span>
                </button>
                <div v-if="!roleLoading && roles.length === 0" class="role-empty">暂无可查看角色</div>
              </section>
              <section class="permission-panel">
                <template v-if="selectedRole">
                  <div class="permission-heading">
                    <div><span class="detail-kicker">ROLE PERMISSIONS</span><h2>{{ selectedRole.role.roleName }}</h2><p>{{ selectedRole.role.roleCode }} · {{ selectedRole.permissions.length }} 项已授权</p></div>
                    <span v-if="selectedRole.role.privileged" class="protected-label">三员保护角色</span>
                    <span v-else class="editable-label">{{ selectedRole.role.status === 'ACTIVE' ? '普通角色 · 已启用' : '普通角色 · 已停用' }}</span>
                    <button v-if="canManageRoles && !selectedRole.role.privileged" class="permission-action" type="button" :disabled="roleSaving" @click="changeRoleStatus(selectedRole.role)">{{ roleSaving ? '处理中…' : selectedRole.role.status === 'ACTIVE' ? '停用角色' : '启用角色' }}</button>
                  </div>
                  <div v-if="roleMessage" class="action-success" role="status">{{ roleMessage }}</div>
                  <div v-if="selectedRole.role.privileged" class="protected-note">该角色属于三员分立体系。为避免职责冲突，不能在普通角色工作台中修改其权限。</div>
                  <section v-if="roleDataScope" class="permission-group">
                    <div class="permission-group-title"><strong>数据范围</strong><span>多个角色按可见范围并集生效</span></div>
                    <div class="permission-row">
                      <div class="permission-description">
                        <strong>控制此角色可查看的用户数据</strong>
                        <small>范围在服务端强制执行；未配置时默认仅本人</small>
                      </div>
                      <select v-model="selectedDataScope" class="filter-select" :disabled="!canManageRoles || selectedRole.role.privileged || roleSaving" aria-label="角色数据范围">
                        <option value="SELF">仅本人</option>
                        <option value="DEPARTMENT">本部门</option>
                        <option value="DEPARTMENT_TREE">本部门及下级部门</option>
                        <option value="ALL">全部数据</option>
                      </select>
                      <button v-if="canManageRoles && !selectedRole.role.privileged" class="permission-action" type="button" :disabled="roleSaving || selectedDataScope === roleDataScope.scopeType" @click="saveRoleDataScope">{{ roleSaving ? '处理中…' : '保存范围' }}</button>
                    </div>
                    <p class="security-note">三员分立角色固定为全部数据范围，不允许通过普通角色工作台修改。</p>
                  </section>
                  <div v-for="[group, items] in permissionGroups" :key="group" class="permission-group">
                    <div class="permission-group-title"><strong>{{ group }}</strong><span>{{ items.filter(item => assignedPermissionCodes.has(item.permissionCode)).length }} / {{ items.length }} 已授权</span></div>
                    <div v-for="permission in items" :key="permission.permissionCode" class="permission-row">
                      <div class="permission-description"><strong>{{ permission.permissionName }}</strong><small>{{ permission.permissionCode }}</small><span>{{ permission.description }}</span></div>
                      <button v-if="canManageRoles && assignedPermissionCodes.has(permission.permissionCode)" class="permission-action revoke" type="button" :disabled="selectedRole.role.privileged || roleSaving" @click="changeRolePermission(permission, false)">{{ roleSaving ? '处理中…' : '撤销' }}</button>
                      <button v-else-if="canManageRoles" class="permission-action grant" type="button" :disabled="selectedRole.role.privileged || roleSaving" @click="changeRolePermission(permission, true)">{{ roleSaving ? '处理中…' : '授予' }}</button>
                    </div>
                  </div>
                  <p class="security-note">权限变更由服务端实时校验操作者权限，并与审计事件在同一事务中提交。重复授权或撤销不会产生重复审计记录。</p>
                </template>
                <div v-else class="role-detail-empty"><span class="placeholder-icon">◇</span><strong>选择一个角色</strong><p>从左侧角色目录选择角色，查看权限并进行授权管理。</p></div>
              </section>
            </div>
          </template>
          <template v-else-if="securityTab === 'menus' && canReadMenus">
            <div class="page-toolbar">
              <div><h2>工作台菜单目录</h2><p>菜单数据由数据库维护；页面标识仍受服务端注册表约束，菜单可见性不替代业务 API 授权。</p></div>
              <button class="primary-button" type="button" :disabled="menuLoading" @click="loadMenuCatalog">{{ menuLoading ? '正在加载…' : '刷新目录' }}</button>
            </div>
            <div v-if="menuError" class="feedback error-feedback" role="alert"><strong>菜单管理暂不可用</strong><p>{{ menuError }}</p></div>
            <div v-if="menuMessage" class="feedback success-feedback" role="status">{{ menuMessage }}</div>
            <div class="table-scroll"><table><thead><tr><th>菜单树 / 父级</th><th>页面</th><th>所需权限</th><th>同级排序</th><th>状态</th><th>操作</th></tr></thead><tbody>
              <tr v-for="item in menuTreeRows" :key="item.code">
                <td><div :style="{ paddingLeft: (item.depth * 22) + 'px' }"><strong>{{ item.depth ? '↳ ' : '◆ ' }}{{ item.label }}</strong><div class="muted">{{ item.code }} · #{{ item.id }}<span v-if="item.parentLabel"> · 父级：{{ item.parentLabel }}</span></div></div></td>
                <td>{{ item.pageKey }}</td><td>{{ item.requiredPermissionCodes.length ? item.requiredPermissionCodes.join(item.permissionMatchMode === 'ALL' ? ' + ' : ' / ') : '登录可见' }}<div v-if="item.requiredPermissionCodes.length" class="muted">{{ item.permissionMatchMode === 'ALL' ? '必须全部满足' : '满足任意一项' }}</div></td><td>{{ item.sortOrder }}</td>
                <td><span class="user-status" :class="item.status.toLowerCase()">{{ item.status === 'ACTIVE' ? '启用' : '已停用' }}</span></td>
                <td><button v-if="canManageMenus" class="text-button" type="button" @click="editMenuItem(item)">编辑 / 调整父级</button><button v-if="canManageMenus && canMoveMenuItem(item, 'UP')" class="text-button" type="button" @click="moveMenuItem(item, 'UP')">上移</button><button v-if="canManageMenus && canMoveMenuItem(item, 'DOWN')" class="text-button" type="button" @click="moveMenuItem(item, 'DOWN')">下移</button><button v-if="canManageMenus" class="text-button" type="button" @click="toggleMenuItem(item)">{{ item.status === 'ACTIVE' ? '停用' : '启用' }}</button></td>
              </tr>
              <tr v-if="!menuRecords.length"><td colspan="6" class="empty-state">暂无菜单配置。</td></tr>
            </tbody></table></div>
            <div v-if="canManageMenus" class="page-toolbar"><p>新增菜单必须引用已启用的页面注册项；组件仍受安全白名单约束。</p><button class="primary-button" type="button" :disabled="!availableMenuPageKeys.length" @click="createMenuItem">新增菜单</button></div>
          </template>
          <template v-else-if="securityTab === 'pages' && canReadMenus">
            <div class="page-toolbar">
              <div><h2>安全页面注册表</h2><p>数据库只登记站内路径与已打包组件标识；不支持外部 URL、任意脚本或运行时远程组件。</p></div>
              <button class="primary-button" type="button" :disabled="pageRegistryLoading" @click="loadPageRegistry">{{ pageRegistryLoading ? '正在加载…' : '刷新注册表' }}</button>
            </div>
            <div v-if="pageRegistryError" class="feedback error-feedback" role="alert"><strong>页面注册操作失败</strong><p>{{ pageRegistryError }}</p></div>
            <div v-if="pageRegistryMessage" class="action-success" role="status">{{ pageRegistryMessage }}</div>
            <div class="table-scroll"><table><thead><tr><th>页面标识</th><th>名称</th><th>站内路径</th><th>组件白名单</th><th>绑定模型</th><th>状态</th><th>操作</th></tr></thead><tbody>
              <tr v-for="pageItem in pageRegistry" :key="pageItem.pageKey">
                <td><strong>{{ pageItem.pageKey }}</strong></td><td>{{ pageItem.label }}</td><td><code>{{ pageItem.routePath }}</code></td><td>{{ pageItem.componentKey }}</td><td>{{ pageItem.modelId ?? '—' }}</td>
                <td><span class="user-status" :class="pageItem.status.toLowerCase()">{{ pageItem.status === 'ACTIVE' ? '启用' : '已停用' }}</span></td>
                <td><button v-if="canManageMenus && pageItem.status === 'ACTIVE'" class="text-button" type="button" @click="editPageRegistration(pageItem)">编辑</button><button v-if="canManageMenus" class="text-button" type="button" @click="togglePageRegistration(pageItem)">{{ pageItem.status === 'ACTIVE' ? '停用' : '启用' }}</button></td>
              </tr>
              <tr v-if="!pageRegistry.length"><td colspan="7" class="empty-state">暂无页面注册。</td></tr>
            </tbody></table></div>
            <div v-if="canManageMenus" class="page-toolbar"><p>新增页面只能选择当前前端已打包的六种组件；一个组件可被多个独立页面标识复用。</p><button class="primary-button" type="button" @click="createPageRegistration">注册页面</button></div>
          </template>
          <template v-else-if="securityTab === 'mfa'">
            <div class="page-toolbar">
              <div><h2>账号多因素认证</h2><p>先绑定并验证认证器，再单独启用。启用后将结束当前会话，后续登录必须完成二次验证。</p></div>
              <button class="primary-button" type="button" :disabled="mfaStatusLoading || mfaBusy" @click="loadMfaStatus">{{ mfaStatusLoading ? '正在刷新…' : '刷新状态' }}</button>
            </div>
            <div v-if="mfaError" class="feedback error-feedback" role="alert"><strong>多因素认证操作失败</strong><p>{{ mfaError }}</p></div>
            <div v-if="mfaMessage" class="action-success" role="status">{{ mfaMessage }}</div>
            <div v-if="mfaStatusLoading && !mfaStatus" class="login-loading">正在读取账号安全状态…</div>
            <section v-else-if="mfaStatus" class="mfa-status-card">
              <div class="mfa-status-heading">
                <div><span class="detail-kicker">ACCOUNT SECURITY</span><h3>登录保护</h3><p>绑定确认与正式启用是两个独立步骤，避免未验证的密钥改变登录方式。</p></div>
                <span class="mfa-state-pill" :class="mfaStatus.enabled ? 'enabled' : 'inactive'">{{ mfaStatus.enabled ? '已启用' : mfaStatus.confirmed ? '待启用' : mfaStatus.pending ? '待验证' : '未绑定' }}</span>
              </div>
              <template v-if="recoveryCodesVisible">
                <p class="mfa-guidance">多因素认证已经启用。恢复码仅展示这一次，请逐条保存到安全位置，不要发送给他人。</p>
                <div class="recovery-code-grid"><code v-for="code in recoveryCodes" :key="code">{{ code }}</code></div>
                <div class="mfa-actions">
                  <button class="secondary-button" type="button" @click="copyRecoveryCodes">复制全部恢复码</button>
                  <button v-if="mfaActivationPendingLogout" class="primary-button" type="button" @click="finishMfaActivation">我已保存，前往重新登录</button>
                  <button v-else class="primary-button" type="button" @click="recoveryCodesVisible = false">我已保存，返回安全设置</button>
                </div>
              </template>
              <template v-else-if="mfaStatus.enabled">
                <p class="mfa-guidance">此账号已启用多因素认证。登录时需要密码和认证器动态验证码；恢复码只能使用一次。轮换恢复码需要再次验证当前动态验证码或一枚未使用的恢复码。</p>
                <div class="mfa-actions">
                  <button class="secondary-button" type="button" @click="recoveryRotateOpen = !recoveryRotateOpen; mfaResetOpen = false">{{ recoveryRotateOpen ? '取消轮换' : '轮换恢复码' }}</button>
                  <button class="secondary-button" type="button" @click="mfaResetOpen = !mfaResetOpen; recoveryRotateOpen = false">{{ mfaResetOpen ? '取消重置' : '更换或丢失认证器' }}</button>
                </div>
                <form v-if="mfaResetOpen" class="mfa-inline-form" @submit.prevent="resetMfaAuthenticator">
                  <label>当前动态验证码或未使用恢复码<input v-model="mfaResetCode" maxlength="32" autocomplete="one-time-code" placeholder="6位验证码或32位恢复码" required></label>
                  <button class="primary-button" type="submit" :disabled="mfaBusy">{{ mfaBusy ? '正在重置…' : '验证并重新绑定认证器' }}</button>
                  <p class="form-hint">请使用尚未在登录中使用过的动态验证码，或一枚未使用恢复码。重置会撤销旧认证器和全部旧恢复码；验证成功后请立即绑定新认证器并重新启用 MFA。</p>
                </form>
                <form v-if="recoveryRotateOpen" class="mfa-inline-form" @submit.prevent="rotateRecoveryCodes">
                  <label>当前动态验证码或未使用恢复码<input v-model="recoveryRotateCode" maxlength="32" autocomplete="one-time-code" placeholder="6位验证码或32位恢复码" required></label>
                  <button class="primary-button" type="submit" :disabled="mfaBusy">{{ mfaBusy ? '正在轮换…' : '验证并轮换恢复码' }}</button>
                  <p class="form-hint">请使用尚未在登录中使用过的动态验证码，或一枚未使用恢复码。轮换成功后，旧恢复码立即全部失效，新恢复码只展示一次。</p>
                </form>
              </template>
              <template v-else-if="mfaStatus.confirmed">
                <p class="mfa-guidance">认证器已绑定并验证，但尚未启用。绑定确认时使用的验证码已被标记为已使用；请等待认证器刷新到下一组6位动态验证码，再启用 MFA。若已丢失当前认证器，可在 MFA 尚未启用时重新生成绑定密钥。</p>
                <button class="secondary-button" type="button" :disabled="mfaBusy" @click="beginMfaEnrollment">重新生成绑定密钥</button>
                <form class="mfa-inline-form" @submit.prevent="activateMfa">
                  <label>认证器动态验证码<input v-model="mfaActivateCode" inputmode="numeric" autocomplete="one-time-code" maxlength="6" pattern="[0-9]{6}" placeholder="000000" required></label>
                  <button class="primary-button" type="submit" :disabled="mfaBusy">{{ mfaBusy ? '正在启用…' : '启用多因素认证' }}</button>
                </form>
              </template>
              <template v-else-if="mfaStatus.pending">
                <p class="mfa-guidance">绑定密钥已生成，需在有效期内通过认证器验证码确认。若原密钥已丢失，可重新生成并替换旧密钥。</p>
                <button class="secondary-button" type="button" :disabled="mfaBusy" @click="beginMfaEnrollment">重新生成绑定密钥</button>
              </template>
              <template v-else>
                <p class="mfa-guidance">当前账号尚未绑定认证器。建议使用支持 TOTP 的认证器应用完成绑定。</p>
                <button class="primary-button" type="button" :disabled="mfaBusy" @click="beginMfaEnrollment">{{ mfaBusy ? '正在生成…' : '开始绑定认证器' }}</button>
              </template>
            </section>
            <section v-if="mfaSecret" class="mfa-enrollment-card">
              <span class="detail-kicker">AUTHENTICATOR SETUP</span>
              <h3>添加 Duno 认证器</h3>
              <p>在认证器应用中新增账户，手动输入以下密钥；随后输入应用生成的当前6位验证码完成绑定。</p>
              <div class="mfa-secret-value">{{ mfaSecret }}</div>
              <button class="secondary-button" type="button" @click="copyMfaSecret">复制绑定密钥</button>
              <p v-if="mfaStatus?.pendingExpiresAt" class="form-hint">当前绑定密钥有效期至 {{ new Date(mfaStatus.pendingExpiresAt).toLocaleString() }}。</p>
              <details class="mfa-uri-details"><summary>查看完整配置 URI</summary><code>{{ mfaProvisioningUri }}</code></details>
              <form class="mfa-inline-form" @submit.prevent="confirmMfaEnrollment">
                <label>认证器动态验证码<input v-model="mfaConfirmCode" inputmode="numeric" autocomplete="one-time-code" maxlength="6" pattern="[0-9]{6}" placeholder="000000" required></label>
                <button class="primary-button" type="submit" :disabled="mfaBusy">{{ mfaBusy ? '正在验证…' : '确认绑定' }}</button>
              </form>
              <p class="form-hint">绑定密钥有效期为10分钟。确认绑定后仍需完成独立的启用步骤。</p>
            </section>
          </template>
          <template v-else>
            <div class="page-toolbar">
              <div><h2>登录会话</h2><p>查看当前账号已登记的浏览器会话。撤销其他会话后，目标设备下次请求时会被强制退出。</p></div>
              <button class="primary-button" type="button" :disabled="sessionsLoading" @click="loadUserSessions">{{ sessionsLoading ? '正在刷新…' : '刷新会话' }}</button>
            </div>
            <div v-if="sessionsError" class="feedback error-feedback" role="alert"><strong>会话管理暂不可用</strong><p>{{ sessionsError }}</p><button class="text-button" type="button" @click="loadUserSessions">重试</button></div>
            <div v-if="sessionsMessage" class="action-success" role="status">{{ sessionsMessage }}</div>
            <div class="table-panel">
              <div class="table-meta"><span>账号会话</span><span>{{ sessionsLoading ? '正在读取…' : userSessions.length + ' 个未过期会话' }}</span></div>
              <div class="table-scroll"><table><thead><tr><th>设备与来源</th><th>创建时间</th><th>最近活动</th><th>过期时间</th><th>状态</th><th>操作</th></tr></thead>
                <tbody>
                  <tr v-for="session in userSessions" :key="session.sessionToken">
                    <td><strong>{{ session.userAgent || '未知客户端' }}</strong><div class="muted">{{ session.ipAddress || '未知 IP' }}</div></td>
                    <td class="date-cell">{{ formatDate(session.createdAt) }}</td>
                    <td class="date-cell">{{ formatDate(session.lastSeenAt) }}</td>
                    <td class="date-cell">{{ formatDate(session.expiresAt) }}</td>
                    <td><span class="user-status" :class="session.revoked ? 'disabled' : session.current ? 'active' : 'pending'">{{ session.revoked ? '已撤销' : session.current ? '当前会话' : '有效' }}</span></td>
                    <td><button v-if="!session.revoked" class="text-button danger-text" type="button" :disabled="sessionRevoking !== null" @click="revokeUserSession(session)">{{ sessionRevoking === session.sessionToken ? '正在撤销…' : session.current ? '退出当前会话' : '撤销会话' }}</button><span v-else class="muted">已失效</span></td>
                  </tr>
                  <tr v-if="!sessionsLoading && userSessions.length === 0"><td colspan="6" class="empty-state"><strong>暂无其他会话记录</strong><span>当前登录会话将在首次访问安全中心时登记。</span></td></tr>
                </tbody>
              </table></div>
            </div>
            <p class="security-note">会话列表仅包含当前账号。数据库只保存会话标识的 SHA-256 摘要，不保存原始 Session ID；撤销记录会写入安全审计。</p>
          </template>
        </template>

        <template v-else-if="activeComponent === 'audit'">
          <div class="page-toolbar">
            <div><h2>安全审计事件</h2><p>按事件类型、操作者、关联用户和发生时间检索安全操作记录。审计详情仅向具备审计读取权限的账号开放。</p></div>
            <button class="primary-button" type="button" :disabled="auditLoading" @click="loadAuditEvents()">{{ auditLoading ? '正在加载…' : '刷新事件' }}</button><button class="secondary-button" type="button" :disabled="auditExportLoading" @click="exportAuditEvents">{{ auditExportLoading ? '正在导出…' : '导出筛选结果 CSV' }}</button><button class="back-button" type="button" :disabled="chainVerifyLoading" @click="verifyAuditChain">{{ chainVerifyLoading ? '正在核验…' : '核验审计链' }}</button>
          </div>
          <div v-if="chainVerification || chainVerifyError" class="chain-verification" :class="{ 'chain-valid': chainVerification?.valid, 'chain-invalid': chainVerification && !chainVerification.valid }" role="status">
            <div v-if="chainVerification"><strong>{{ chainVerification.valid ? '审计链完整性校验通过' : '发现审计链完整性异常' }}</strong><span>已核验 {{ chainVerification.checkedEvents }} 条记录</span><span v-if="!chainVerification.valid">异常位置：{{ chainVerification.firstInvalidPosition }} · {{ chainVerification.failureCode }}</span></div>
            <div v-if="chainVerifyError" class="detail-error">{{ chainVerifyError }}</div>
          </div>
          <div class="filter-toolbar">
            <label>事件类型<input v-model="auditEventType" maxlength="80" placeholder="例如 USER_CREATED" @keydown.enter="loadAuditEvents(true)"></label>
            <label>操作者用户名<input v-model="auditActorUsername" maxlength="64" placeholder="精确匹配用户名" @keydown.enter="loadAuditEvents(true)"></label>
            <label>关联用户用户名<input v-model="auditSubjectUsername" maxlength="64" placeholder="精确匹配用户名" @keydown.enter="loadAuditEvents(true)"></label>
            <label>开始时间<input v-model="auditFrom" type="datetime-local" aria-label="审计开始时间"></label>
            <label>结束时间<input v-model="auditTo" type="datetime-local" aria-label="审计结束时间"></label>
            <button class="primary-button" type="button" :disabled="auditLoading" @click="loadAuditEvents(true)">筛选</button>
            <button class="text-button" type="button" :disabled="auditLoading" @click="auditEventType = ''; auditActorUsername = ''; auditSubjectUsername = ''; auditFrom = ''; auditTo = ''; loadAuditEvents(true)">清除</button>
          </div>
          <div v-if="auditError" class="feedback error-feedback" role="alert"><strong>审计事件暂不可用</strong><p>{{ auditError }}</p><button class="text-button" type="button" @click="loadAuditEvents()">重试</button></div>
          <div v-if="auditExportError" class="feedback error-feedback" role="alert"><strong>导出未完成</strong><p>{{ auditExportError }}</p></div>
          <div v-else class="table-panel">
            <div class="table-meta"><span>事件记录</span><span>{{ auditLoading ? '正在加载…' : `共 ${auditTotal} 条记录` }}</span></div>
            <div class="table-scroll"><table><thead><tr><th>发生时间</th><th>事件类型</th><th>操作者</th><th>关联用户</th><th>详情</th></tr></thead>
              <tbody>
                <tr v-for="event in auditEvents" :key="event.id">
                  <td class="date-cell">{{ formatDate(event.occurredAt) }}</td>
                  <td><button class="text-button audit-event-filter" type="button" :aria-label="`按事件类型筛选 ${event.eventType}`" @click="auditEventType = event.eventType; loadAuditEvents(true)">{{ event.eventType }}</button><small class="muted">#{{ event.id }}</small></td>
                  <td>{{ event.actorDisplayName || event.actorUsername || (event.actorUserId ? `用户 #${event.actorUserId}` : '系统 / 匿名操作') }}</td>
                  <td>{{ event.subjectDisplayName || event.subjectUsername || (event.subjectUserId ? `用户 #${event.subjectUserId}` : '—') }}</td>
                  <td><details class="audit-detail"><summary>查看详情</summary><pre>{{ formatAuditDetail(event.detailJson) }}</pre></details></td>
                </tr>
                <tr v-if="!auditLoading && auditEvents.length === 0"><td colspan="5" class="empty-state"><strong>暂无匹配的审计事件</strong><span>调整筛选条件或稍后刷新。</span></td></tr>
                <tr v-if="auditLoading && auditEvents.length === 0"><td colspan="5" class="empty-state">正在读取审计记录…</td></tr>
              </tbody>
            </table></div>
            <div class="pagination"><span>第 {{ auditPage + 1 }} / {{ auditPageCount }} 页</span><div><button type="button" :disabled="auditPage === 0 || auditLoading" @click="auditPage--; loadAuditEvents()">上一页</button><button type="button" :disabled="auditPage + 1 >= auditPageCount || auditLoading" @click="auditPage++; loadAuditEvents()">下一页</button></div></div>
          </div>
          <p class="security-note">此处为只读检索界面，不提供审计记录修改或删除操作。审计哈希链支持独立完整性核验；筛选结果按发生时间倒序排列。</p>
        </template>
        <template v-else-if="activeComponent === 'model-records'">
          <div class="page-toolbar">
            <div><h2>{{ title }}</h2><p>这是绑定在线数据模型的通用业务数据页面。记录操作始终由模型级、字段级和行级服务端权限控制。</p></div>
            <button class="primary-button" type="button" :disabled="runtimeRecordPageLoading" @click="refreshActiveModelPage">刷新业务数据</button>
          </div>
          <div v-if="runtimeRecordError" class="feedback error-feedback" role="alert"><strong>业务数据页面暂不可用</strong><p>{{ runtimeRecordError }}</p></div>
          <div v-if="runtimeRecordPage" class="security-note">已载入模型 {{ runtimeRecordPage.modelCode }} · 发布版本 v{{ runtimeRecordPage.releaseNumber }}。业务数据操作窗口已打开；关闭窗口后可从此页面重新进入。</div>
          <div v-else class="role-detail-empty"><strong>正在初始化业务数据页面</strong><p>系统正在验证模型发布状态和当前用户的读取权限。</p></div>
        </template>
        <template v-else-if="activeComponent === 'developer'">
          <div class="page-toolbar">
            <div><h2>数据模型草稿</h2><p>定义业务实体和字段。当前阶段仅保存模型元数据，不会直接执行建表或修改业务数据。</p></div>
            <div class="toolbar-actions">
              <button class="back-button" type="button" :disabled="dataModelLoading" @click="loadDataModels">{{ dataModelLoading ? '正在刷新…' : '刷新目录' }}</button>
              <button class="primary-button" type="button" @click="resetModelDraft">新建模型</button>
            </div>
          </div>
          <div v-if="dataModelError" class="feedback error-feedback" role="alert"><strong>数据模型操作未完成</strong><p>{{ dataModelError }}</p></div>
          <div v-if="dataModelMessage" class="action-success" role="status">{{ dataModelMessage }}</div>
          <div class="model-workspace">
            <section class="role-list-panel model-list-panel">
              <div class="table-meta"><span>模型目录</span><span>{{ dataModelLoading ? '正在加载…' : dataModels.length + ' 个模型' }}</span></div>
              <button v-for="model in dataModels" :key="model.id" type="button" class="role-item"
                :class="{ selected: modelDraftId === model.id }" @click="openDataModel(model.id)">
                <span class="role-symbol">模</span>
                <span class="role-copy"><strong>{{ model.modelName }}</strong><small>{{ model.modelCode }}</small></span>
                <span class="role-count">{{ model.fieldCount }} 字段 · {{ model.status === 'DRAFT' ? '草稿' : '已归档' }}</span>
              </button>
              <div v-if="!dataModelLoading && !dataModels.length" class="role-empty">还没有模型，创建第一个业务模型开始建模。</div>
            </section>
            <section class="permission-panel model-editor-panel">
              <template>
                <div class="permission-heading">
                  <div><span class="detail-kicker">DATA MODEL DESIGNER</span><h2>{{ modelDraftId === null ? '新建模型' : modelDraftName }}</h2>
                    <p>{{ modelDraftId === null ? '先定义模型标识，再添加字段。' : '版本 v' + modelDraftVersion + ' · ' + modelDraftCode }}</p></div>
                  <span class="editable-label">{{ modelDraftStatus === 'DRAFT' ? '草稿' : '已归档' }}</span>
                </div>
                <div class="model-form-grid">
                  <label v-if="modelDraftId === null">模型编码<input v-model="modelDraftCode" maxlength="63" placeholder="例如 customer_profile" autocomplete="off"></label>
                  <label>模型名称<input v-model="modelDraftName" maxlength="128" placeholder="例如 客户档案"></label>
                  <label class="model-description-field">模型说明<textarea v-model="modelDraftDescription" maxlength="512" rows="2" placeholder="描述模型用途和业务边界"></textarea></label>
                </div>
                <div class="model-fields-heading"><div><strong>字段定义</strong><span>{{ modelDraftFields.length }} / 100</span></div>
                  <button class="secondary-button" type="button" :disabled="modelDraftStatus !== 'DRAFT' || modelDraftFields.length >= 100" @click="addModelField">添加字段</button></div>
                <div v-if="modelDraftFields.length" class="model-field-list">
                  <div v-for="(field, index) in modelDraftFields" :key="index" class="model-field-row">
                    <label>字段编码<input v-model="field.fieldCode" maxlength="63" :disabled="modelDraftStatus !== 'DRAFT'" placeholder="customer_name"></label>
                    <label>字段名称<input v-model="field.fieldName" maxlength="128" :disabled="modelDraftStatus !== 'DRAFT'" placeholder="客户名称"></label>
                    <label>数据类型<select v-model="field.fieldType" :disabled="modelDraftStatus !== 'DRAFT'"><option v-for="option in fieldTypeOptions" :key="option.value" :value="option.value">{{ option.label }}</option></select></label>
                    <label v-if="field.fieldType === 'STRING' || field.fieldType === 'TEXT'">最大长度<input v-model.number="field.lengthLimit" type="number" min="1" max="4000" :disabled="modelDraftStatus !== 'DRAFT'"></label>
                    <div class="model-field-options">
                      <label><input v-model="field.required" type="checkbox" :disabled="modelDraftStatus !== 'DRAFT'"> 必填</label>
                      <label><input v-model="field.uniqueValue" type="checkbox" :disabled="modelDraftStatus !== 'DRAFT'"> 唯一值</label>
                      <label><input v-model="field.sensitive" type="checkbox" :disabled="modelDraftStatus !== 'DRAFT'"> 敏感字段（需单独授权）</label>
                      <button class="text-button danger-text" type="button" :disabled="modelDraftStatus !== 'DRAFT'" @click="removeModelField(index)">移除</button>
                    </div>
                  </div>
                </div>
                <div v-else class="role-detail-empty model-empty"><span class="placeholder-icon">▦</span><strong>尚未添加字段</strong><p>字段编码使用小写字母、数字和下划线，例如 customer_name。</p></div>
                <section class="security-event-list model-relations-editor">
                  <div class="model-fields-heading">
                    <div><strong>模型关联关系</strong><span>{{ modelRelations.length }} 条 · 目标字段必须为 id 或单列唯一字段</span></div>
                    <button class="secondary-button" type="button" :disabled="modelDraftStatus !== 'DRAFT' || modelDraftId === null || modelRelations.length >= 50" @click="addModelRelation">添加关联</button>
                  </div>
                  <div v-if="modelRelationsLoading" class="role-detail-empty">正在读取模型关系…</div>
                  <div v-for="(relation, index) in modelRelations" :key="relation.relationCode + ':' + index" class="model-field-row">
                    <label>关系编码<input v-model="relation.relationCode" maxlength="48" :disabled="modelDraftStatus !== 'DRAFT'" placeholder="customer_account"></label>
                    <label>目标模型<select v-model.number="relation.targetModelId" :disabled="modelDraftStatus !== 'DRAFT'">
                      <option :value="0" disabled>选择已发布目标模型</option>
                      <option v-for="target in dataModels.filter(item => item.id !== modelDraftId)" :key="target.id" :value="target.id">{{ target.modelName }} · {{ target.modelCode }}</option>
                    </select></label>
                    <label>源字段<select v-model="relation.sourceFieldCode" :disabled="modelDraftStatus !== 'DRAFT'">
                      <option v-for="field in modelDraftFields" :key="field.fieldCode" :value="field.fieldCode">{{ field.fieldName }} · {{ field.fieldCode }} ({{ field.fieldType }})</option>
                    </select></label>
                    <label>目标字段<input v-model="relation.targetFieldCode" maxlength="63" :disabled="modelDraftStatus !== 'DRAFT'" placeholder="id 或唯一字段编码"></label>
                    <label>删除动作<select v-model="relation.onDelete" :disabled="modelDraftStatus !== 'DRAFT'">
                      <option>NO ACTION</option><option>RESTRICT</option><option>CASCADE</option><option>SET NULL</option>
                    </select></label>
                    <label>更新动作<select v-model="relation.onUpdate" :disabled="modelDraftStatus !== 'DRAFT'">
                      <option>NO ACTION</option><option>RESTRICT</option><option>CASCADE</option><option>SET NULL</option>
                    </select></label>
                    <button class="text-button danger-text" type="button" :disabled="modelDraftStatus !== 'DRAFT'" @click="removeModelRelation(index)">移除关联</button>
                  </div>
                  <p v-if="!modelRelations.length && !modelRelationsLoading" class="role-detail-empty">尚未定义关联。关联定义只保存模型元数据，目标模型必须已有发布版本。</p>
                  <div class="model-editor-actions">
                    <button class="secondary-button" type="button" :disabled="modelRelationsLoading || modelRelationPreviewLoading" @click="previewModelRelations">{{ modelRelationPreviewLoading ? '生成中…' : '关系 SQL 预览' }}</button>
                    <button class="secondary-button" type="button" :disabled="modelRelationDriftLoading || !modelReleases.length" @click="inspectModelRelationDrift">{{ modelRelationDriftLoading ? '核验中…' : '物理外键漂移核验' }}</button>
                    <button class="primary-button" type="button" :disabled="modelRelationsSaving || modelSaving || modelDraftStatus !== 'DRAFT' || modelDraftId === null" @click="saveModelRelations">{{ modelRelationsSaving ? '保存中…' : '保存关系定义' }}</button>
                  </div>
                  <div v-if="modelRelationPreview" class="model-migration-changes">
                    <div v-for="(statement, index) in modelRelationPreview.statements" :key="index" class="model-migration-change"><code>{{ statement }}</code></div>
                    <div v-for="note in modelRelationPreview.notes" :key="note" class="model-migration-change"><small>{{ note }}</small></div>
                    <p v-if="!modelRelationPreview.statements.length" class="role-detail-empty">当前没有可生成的外键 SQL。</p>
                  </div>
                  <div v-if="modelRelationDrift" class="model-migration-changes">
                    <div class="model-migration-change"><strong>核验状态：{{ modelRelationDrift.status }}</strong><span>发布快照完整性：{{ modelRelationDrift.releaseIntegrityVerified ? '通过' : '未通过/尚无发布' }}</span></div>
                    <div v-for="(difference, index) in modelRelationDrift.differences" :key="difference.constraintName + ':' + index" class="model-migration-change">
                      <strong>{{ difference.constraintName }} · {{ difference.status }}</strong>
                      <span>源字段：{{ difference.expectedSourceField }} / {{ difference.actualSourceField ?? '缺失' }} · 目标字段：{{ difference.expectedTargetField }} / {{ difference.actualTargetField ?? '缺失' }}</span>
                      <small>删除：{{ difference.expectedOnDelete }} / {{ difference.actualOnDelete ?? '缺失' }} · 更新：{{ difference.expectedOnUpdate }} / {{ difference.actualOnUpdate ?? '缺失' }}</small>
                    </div>
                    <p v-for="note in modelRelationDrift.notes" :key="note" class="security-note">{{ note }}</p>
                  </div>
                </section>
                <div class="model-editor-footer">
                  <span>系统保留字段（id、created_at、updated_at 等）由平台统一管理。</span>
                  <div><button v-if="modelDraftId !== null && modelDraftStatus === 'DRAFT'" class="back-button" type="button" :disabled="modelSaving || modelPreviewLoading" @click="previewModelSql">{{ modelPreviewLoading ? '生成中…' : 'SQL 预览' }}</button>
                    <button v-if="modelDraftId !== null && modelDraftStatus === 'DRAFT'" class="back-button" type="button" :disabled="modelMigrationLoading || modelSaving" @click="loadModelMigrationPlan">{{ modelMigrationLoading ? '分析中…' : '迁移风险分析' }}</button>
                    <button v-if="modelDraftId !== null && modelDraftStatus === 'DRAFT'" class="back-button" type="button" :disabled="modelSaving || modelPublishing || modelPreviewLoading" @click="publishModelDraft">{{ modelPublishing ? '发布中…' : '发布版本' }}</button>
                    <button v-if="modelDraftId !== null && modelDraftStatus === 'DRAFT'" class="back-button" type="button" :disabled="modelSaving" @click="archiveDataModel">归档草稿</button>
                    <button class="primary-button" type="button" :disabled="modelSaving || modelDraftStatus !== 'DRAFT'" @click="saveModelDraft">{{ modelSaving ? '正在保存…' : '保存模型草稿' }}</button></div>
                </div>
              </template>
              <div v-if="modelReleases.length" class="model-release-history">
                <div class="model-fields-heading">
                  <div><strong>已删除记录 / 回收站</strong><span>仅显示记录 ID、版本、删除时间与操作者，不读取业务字段</span></div>
                  <div class="model-editor-actions">
                    <label class="inline-field">保留期限
                      <select v-model.number="deletedRetentionMinimumAgeDays">
                        <option :value="30">30 天</option>
                        <option :value="90">90 天</option>
                        <option :value="180">180 天</option>
                        <option :value="365">365 天</option>
                      </select>
                    </label>
                    <button class="secondary-button" type="button"
                      :disabled="deletedRetentionPreviewLoading"
                      @click="previewDeletedRecordRetention(1)">
                      {{ deletedRetentionPreviewLoading ? '分析中…' : '预览清理候选' }}
                    </button>
                    <button class="secondary-button" type="button"
                      :disabled="deletedRetentionPreviewLoading || !retentionPolicy?.effectivePolicy"
                      @click="previewDeletedRecordRetentionUsingPolicy(1)">
                      按已批准策略预览
                    </button>
                    <button class="secondary-button" type="button"
                      :disabled="deletedModelRecordsLoading"
                      @click="loadDeletedModelRecords(1)">
                      {{ deletedModelRecordsLoading ? '读取中…' : '查看已删除记录' }}
                    </button>
                  </div>
                </div>
                <section class="security-event-list">
                  <div class="model-fields-heading">
                    <div><strong>模型保留策略</strong><span>策略版本不可修改，必须由不同用户独立审批后生效</span></div>
                    <button class="secondary-button" type="button" :disabled="retentionPolicyLoading" @click="loadRetentionPolicy">
                      {{ retentionPolicyLoading ? '读取中…' : '刷新策略' }}
                    </button>
                  </div>
                  <p v-if="retentionPolicy?.effectivePolicy" class="role-detail-empty">
                    当前生效：版本 v{{ retentionPolicy.effectivePolicy.version }} · 最少保留
                    {{ retentionPolicy.effectivePolicy.minimumAgeDays }} 天 · 审批人 #{{ retentionPolicy.effectivePolicy.decidedBy }}
                  </p>
                  <p v-else class="role-detail-empty">尚无已批准的保留策略；需先提交提案并由另一位管理员审批。</p>
                  <div class="model-editor-actions">
                    <label class="inline-field">新保留期限
                      <select v-model.number="retentionPolicyProposalAgeDays">
                        <option :value="30">30 天</option><option :value="90">90 天</option>
                        <option :value="180">180 天</option><option :value="365">365 天</option>
                        <option :value="730">730 天</option>
                      </select>
                    </label>
                    <input v-model="retentionPolicyProposalReason" class="text-input"
                      maxlength="1000" placeholder="填写策略变更原因" />
                    <button class="secondary-button" type="button"
                      :disabled="retentionPolicySaving || !retentionPolicyProposalReason.trim()"
                      @click="proposeRetentionPolicy">
                      {{ retentionPolicySaving ? '提交中…' : '提交策略提案' }}
                    </button>
                  </div>
                  <div v-if="retentionPolicy?.history.length" class="security-event-list">
                    <div v-for="policy in retentionPolicy.history" :key="policy.id" class="model-release-row">
                      <div><strong>策略 v{{ policy.version }} · {{ policy.minimumAgeDays }} 天</strong>
                        <small>提案人 #{{ policy.proposedBy }} · {{ new Date(policy.proposedAt).toLocaleString() }}</small></div>
                      <div><span>{{ policy.decision || '待审批' }}</span><small>{{ policy.reason }}</small></div>
                      <div v-if="!policy.decision" class="model-editor-actions">
                        <button class="text-button" type="button"
                          :disabled="retentionPolicyDecisionBusy !== null"
                          @click="decideRetentionPolicy(policy.id, 'approve')">批准</button>
                        <button class="text-button danger-text" type="button"
                          :disabled="retentionPolicyDecisionBusy !== null"
                          @click="decideRetentionPolicy(policy.id, 'reject')">拒绝</button>
                      </div>
                      <small v-else>审批人 #{{ policy.decidedBy }} · {{ policy.decisionNote || '无审批说明' }}</small>
                    </div>
                  </div>
                </section>
                <section class="security-event-list">
                  <div class="model-fields-heading">
                    <div><strong>双人清理审批批次</strong><span>候选快照绑定策略版本与发布摘要；审批不执行删除</span></div>
                    <div class="model-editor-actions">
                      <button class="secondary-button" type="button"
                        :disabled="cleanupBatchesLoading" @click="loadCleanupBatches">
                        {{ cleanupBatchesLoading ? '读取中…' : '刷新批次' }}
                      </button>
                      <button class="secondary-button" type="button"
                        :disabled="cleanupBatchCreating || !retentionPolicy?.effectivePolicy"
                        @click="createCleanupBatch">
                        {{ cleanupBatchCreating ? '生成快照中…' : '创建审批批次' }}
                      </button>
                    </div>
                  </div>
                  <p class="role-detail-empty">每批最多5000条记录。审批前服务端会重新计算完整候选集；策略、发布版本或候选状态发生变化时将阻止批准。</p>
                  <div v-if="cleanupBatches.length" class="security-event-list">
                    <div v-for="batch in cleanupBatches" :key="batch.id" class="model-release-row">
                      <div><strong>清理批次 #{{ batch.id }} · {{ batch.candidateCount }} 条</strong>
                        <small>策略 v{{ batch.policyVersion }} · 发布 v{{ batch.releaseNumber }} · {{ new Date(batch.requestedAt).toLocaleString() }}</small></div>
                      <div><span>{{ batch.decision || '待独立审批' }}</span>
                        <small>申请人 #{{ batch.requestedBy }} · 摘要 {{ batch.snapshotSha256.slice(0, 16) }}…</small></div>
                      <button class="text-button" type="button"
                        :disabled="cleanupBatchDetailLoading !== null"
                        @click="loadCleanupBatch(batch.id)">
                        {{ cleanupBatchDetailLoading === batch.id ? '读取中…' : '查看快照' }}
                      </button>
                    </div>
                  </div>
                  <p v-else class="role-detail-empty">尚无清理审批批次。</p>
                  <div v-if="selectedCleanupBatch" class="security-event-list">
                    <div class="model-fields-heading">
                      <div><strong>批次 #{{ selectedCleanupBatch.id }} 候选快照</strong>
                        <span>SHA-256：{{ selectedCleanupBatch.snapshotSha256 }}</span></div>
                      <strong>{{ selectedCleanupBatch.candidateCount }} 条</strong>
                    </div>
                    <p class="role-detail-empty">申请人 #{{ selectedCleanupBatch.requestedBy }} · 策略版本 #{{ selectedCleanupBatch.retentionPolicyVersionId }} · 保留 {{ selectedCleanupBatch.minimumAgeDays }} 天</p>
                    <div v-for="candidate in selectedCleanupBatch.candidates" :key="candidate.recordId" class="model-release-row">
                      <div><strong>记录 #{{ candidate.recordId }} · v{{ candidate.recordVersion }}</strong>
                        <small>状态版本 v{{ candidate.stateVersion }} · {{ new Date(candidate.deletedAt).toLocaleString() }}</small></div>
                      <div><span>审计事件 #{{ candidate.auditEventId }}</span>
                        <code :title="candidate.auditEventHash">{{ candidate.auditEventHash.slice(0, 16) }}…</code></div>
                    </div>
                    <div v-if="!selectedCleanupBatch.decision" class="model-editor-actions">
                      <button class="secondary-button" type="button"
                        :disabled="cleanupBatchDecisionBusy !== null"
                        @click="decideCleanupBatch(selectedCleanupBatch.id, 'approve')">
                        {{ cleanupBatchDecisionBusy === selectedCleanupBatch.id ? '提交中…' : '独立批准批次' }}
                      </button>
                      <button class="text-button danger-text" type="button"
                        :disabled="cleanupBatchDecisionBusy !== null"
                        @click="decideCleanupBatch(selectedCleanupBatch.id, 'reject')">拒绝批次</button>
                    </div>
                    <p v-else class="role-detail-empty">审批结果：{{ selectedCleanupBatch.decision }} · 审批人 #{{ selectedCleanupBatch.decidedBy }}</p>
                    <div v-if="selectedCleanupBatch.decision === 'APPROVED'" class="model-editor-actions">
                      <button class="secondary-button" type="button"
                        :disabled="cleanupPreflightBusy !== null"
                        @click="preflightCleanupBatch(selectedCleanupBatch.id)">
                        {{ cleanupPreflightBusy === selectedCleanupBatch.id ? '复核中…' : '执行前安全复核' }}
                      </button>
                      <button class="text-button" type="button"
                        :disabled="cleanupPreflightsLoading"
                        @click="loadCleanupPreflights(selectedCleanupBatch.id)">刷新复核历史</button>
                    </div>
                    <p class="role-detail-empty">复核通过仅表示当前证据与审批一致，不代表授权执行；物理删除始终关闭。</p>
                    <div v-if="cleanupPreflights.length" class="security-event-list">
                      <div v-for="preflight in cleanupPreflights" :key="preflight.id" class="model-release-row">
                        <div><strong>复核 #{{ preflight.id }} · {{ preflight.status }}</strong>
                          <small>执行人 #{{ preflight.performedBy }} · {{ new Date(preflight.performedAt).toLocaleString() }}</small></div>
                        <div><span>复核候选 {{ preflight.checkedCandidateCount }} 条</span>
                          <small>摘要 {{ preflight.checkedSnapshotSha256.slice(0, 16) }}…</small></div>
                        <div v-if="preflight.blockers.length"><small>{{ preflight.blockers.join('、') }}</small></div>
                        <small>物理删除：{{ preflight.physicalDeletionEnabled ? '启用' : '关闭' }}</small>
                      </div>
                    </div>
                    <p v-else class="role-detail-empty">尚无清理前复核记录。</p>
                    <div v-if="selectedCleanupBatch.decision === 'APPROVED'
                      && cleanupPreflights[0]?.status === 'READY_FOR_REVIEW'
                      && !cleanupAuthorizations.some(item => item.cleanupBatchId === selectedCleanupBatch?.id)"
                      class="model-editor-actions">
                      <button class="secondary-button" type="button"
                        :disabled="cleanupAuthorizationBusy !== null"
                        @click="authorizeCleanupBatch(selectedCleanupBatch.id)">
                        {{ cleanupAuthorizationBusy === selectedCleanupBatch.id ? '授权中…' : '创建独立执行授权' }}
                      </button>
                    </div>
                  </div>
                </section>
                <section class="security-event-list">
                  <div class="model-fields-heading">
                    <div><strong>独立执行授权</strong><span>授权人不得创建对应准备任务；授权不代表启用物理删除</span></div>
                    <button class="secondary-button" type="button"
                      :disabled="cleanupAuthorizationsLoading" @click="loadCleanupAuthorizations">
                      {{ cleanupAuthorizationsLoading ? '读取中…' : '刷新授权' }}
                    </button>
                  </div>
                  <div v-if="cleanupAuthorizations.length" class="security-event-list">
                    <div v-for="authorization in cleanupAuthorizations" :key="authorization.id" class="model-release-row">
                      <div><strong>授权 #{{ authorization.id }} · 批次 #{{ authorization.cleanupBatchId }}</strong>
                        <small>授权人 #{{ authorization.authorizedBy }} · {{ new Date(authorization.authorizedAt).toLocaleString() }}</small></div>
                      <div><span>{{ authorization.candidateCount }} 条候选 · 复核 #{{ authorization.cleanupPreflightId }}</span>
                        <small>{{ authorization.physicalDeletionEnabled ? '物理删除已启用' : '物理删除关闭' }}</small></div>
                      <button v-if="authorization.cleanupTaskId === null" class="text-button" type="button"
                        :disabled="cleanupTaskCreating !== null"
                        @click="createCleanupTask(authorization.id)">
                        {{ cleanupTaskCreating === authorization.id ? '创建中…' : '创建准备任务' }}
                      </button>
                      <button v-else class="text-button" type="button"
                        @click="loadCleanupTask(authorization.cleanupTaskId)">
                        查看任务 #{{ authorization.cleanupTaskId }}
                      </button>
                    </div>
                  </div>
                  <p v-else class="role-detail-empty">暂无独立执行授权。需要先完成已批准批次的最新安全复核。</p>
                </section>
                <section class="security-event-list">
                  <div class="model-fields-heading">
                    <div><strong>清理准备任务</strong><span>仅记录准备状态和审计事件，不执行 SQL 或物理删除</span></div>
                    <button class="secondary-button" type="button"
                      :disabled="cleanupTasksLoading" @click="loadCleanupTasks">
                      {{ cleanupTasksLoading ? '读取中…' : '刷新任务' }}
                    </button>
                  </div>
                  <div v-if="cleanupTasks.length" class="security-event-list">
                    <div v-for="task in cleanupTasks" :key="task.id" class="model-release-row">
                      <div><strong>任务 #{{ task.id }} · {{ task.currentStatus }}</strong>
                        <small>批次 #{{ task.cleanupBatchId }} · 授权 #{{ task.executionAuthorizationId }}</small></div>
                      <div><span>创建人 #{{ task.createdBy }}</span><small>{{ new Date(task.createdAt).toLocaleString() }}</small></div>
                      <button class="text-button" type="button"
                        :disabled="cleanupTaskDetailLoading !== null"
                        @click="loadCleanupTask(task.id)">
                        {{ cleanupTaskDetailLoading === task.id ? '读取中…' : '查看事件' }}
                      </button>
                    </div>
                  </div>
                  <p v-else class="role-detail-empty">尚无清理准备任务。</p>
                  <div v-if="cleanupTaskDetail" class="security-event-list">
                    <div class="model-fields-heading">
                      <div><strong>任务 #{{ cleanupTaskDetail.id }} · {{ cleanupTaskDetail.currentStatus }}</strong>
                        <span>创建人 #{{ cleanupTaskDetail.createdBy }} · 授权人 #{{ cleanupTaskDetail.authorizedBy }}</span></div>
                      <strong>{{ cleanupTaskDetail.physicalDeletionEnabled ? '删除已启用' : '物理删除关闭' }}</strong>
                    </div>
                    <div class="model-editor-actions">
                      <button v-if="cleanupTaskDetail.currentStatus === 'CREATED'" class="secondary-button" type="button"
                        :disabled="cleanupTaskEventBusy !== null"
                        @click="appendCleanupTaskEvent(cleanupTaskDetail, 'PREPARING')">开始准备</button>
                      <button v-if="cleanupTaskDetail.currentStatus === 'PREPARING'" class="secondary-button" type="button"
                        :disabled="cleanupTaskEventBusy !== null"
                        @click="appendCleanupTaskEvent(cleanupTaskDetail, 'PREPARED')">标记准备完成</button>
                      <button v-if="['CREATED', 'PREPARING', 'PREPARED'].includes(cleanupTaskDetail.currentStatus)"
                        class="text-button danger-text" type="button" :disabled="cleanupTaskEventBusy !== null"
                        @click="appendCleanupTaskEvent(cleanupTaskDetail, 'BLOCKED')">阻断任务</button>
                      <button v-if="['CREATED', 'PREPARING', 'PREPARED'].includes(cleanupTaskDetail.currentStatus)"
                        class="text-button" type="button" :disabled="cleanupTaskEventBusy !== null"
                        @click="appendCleanupTaskEvent(cleanupTaskDetail, 'CANCELLED')">取消任务</button>
                    </div>
                    <div v-for="event in cleanupTaskDetail.events" :key="event.id" class="model-release-row">
                      <div><strong>{{ event.fromStatus || '—' }} → {{ event.toStatus }}</strong>
                        <small>操作者 #{{ event.actorUserId }} · {{ new Date(event.occurredAt).toLocaleString() }}</small></div>
                      <span>{{ event.note }}</span>
                    </div>
                  </div>
                </section>
                <div v-if="deletedRetentionPreview" class="security-event-list">
                  <div class="model-fields-heading">
                    <div><strong>保留期限预览</strong><span>超过 {{ deletedRetentionPreview.minimumAgeDays }} 天且审计证据完整的已删除记录</span></div>
                    <strong>{{ deletedRetentionPreview.total }} 条候选</strong>
                  </div>
                  <p class="role-detail-empty">只读预览：未删除任何业务记录、状态数据或审计事件。候选资格不代表已获清理审批。</p>
                  <div v-for="candidate in deletedRetentionPreview.candidates" :key="candidate.recordId" class="model-release-row">
                    <div><strong>记录 #{{ candidate.recordId }}</strong><small>记录版本 v{{ candidate.recordVersion }} · 状态版本 v{{ candidate.stateVersion }}</small></div>
                    <div><span>{{ new Date(candidate.deletedAt).toLocaleString() }}</span><small>删除操作者用户 ID：{{ candidate.deletedBy }}</small></div>
                    <div><span>审计事件 #{{ candidate.auditEventId }}</span><code :title="candidate.auditEventHash">{{ candidate.auditEventHash.slice(0, 16) }}…</code></div>
                  </div>
                  <div class="model-editor-footer">
                    <span>第 {{ deletedRetentionPreview.page }} 页 · 仅展示生命周期元数据</span>
                    <div>
                      <button class="back-button" type="button"
                        :disabled="deletedRetentionPreviewLoading || deletedRetentionPreview.page <= 1"
                        @click="previewDeletedRecordRetention(deletedRetentionPreview.page - 1)">上一页</button>
                      <button class="back-button" type="button"
                        :disabled="deletedRetentionPreviewLoading || deletedRetentionPreview.page * deletedRetentionPreview.pageSize >= deletedRetentionPreview.total"
                        @click="previewDeletedRecordRetention(deletedRetentionPreview.page + 1)">下一页</button>
                    </div>
                  </div>
                </div>
                <template v-if="deletedModelRecords">
                  <div v-if="deletedModelRecords.records.length" class="security-event-list">
                    <div v-for="record in deletedModelRecords.records" :key="record.recordId" class="model-release-row">
                      <div><strong>记录 #{{ record.recordId }}</strong><small>记录版本 v{{ record.recordVersion }} · 状态版本 v{{ record.stateVersion }}</small></div>
                      <div><span>删除时间：{{ new Date(record.deletedAt).toLocaleString() }}</span><small>删除操作者用户 ID：{{ record.deletedBy }}</small></div>
                      <button class="text-button" type="button"
                        :disabled="lifecycleHistoryLoading"
                        @click="loadRecordLifecycleHistory(record.recordId, 1)">
                        {{ lifecycleHistoryRecordId === record.recordId ? '隐藏历史' : '操作历史' }}
                      </button>
                      <button class="text-button" type="button"
                        :disabled="deletedModelRestoreBusy !== null"
                        @click="restoreDeletedModelRecord(record)">
                        {{ deletedModelRestoreBusy === record.recordId ? '恢复中…' : '恢复记录' }}
                      </button>
                      <div v-if="lifecycleHistoryRecordId === record.recordId" class="security-event-list">
                        <div v-if="lifecycleHistoryLoading" class="role-detail-empty">正在读取生命周期历史…</div>
                        <template v-else-if="lifecycleHistory">
                          <div v-for="event in lifecycleHistory.events" :key="event.eventId" class="model-release-row">
                            <div>
                              <strong>{{ event.eventType === 'DATA_MODEL_RECORD_SOFT_DELETED' ? '软删除' : '恢复' }}</strong>
                              <small>事件 #{{ event.eventId }} · 审计链位置 {{ event.chainPosition }}</small>
                            </div>
                            <div>
                              <span>{{ new Date(event.occurredAt).toLocaleString() }}</span>
                              <small>操作者用户 ID：{{ event.actorUserId ?? '系统' }} · 记录版本 v{{ event.recordVersion }}</small>
                            </div>
                            <code :title="event.eventHash">{{ event.eventHash.slice(0, 16) }}…</code>
                          </div>
                          <div v-if="!lifecycleHistory.events.length" class="role-detail-empty">暂无生命周期历史事件。</div>
                          <div class="model-editor-footer">
                            <span>共 {{ lifecycleHistory.total }} 条历史 · 第 {{ lifecycleHistory.page }} 页</span>
                            <div>
                              <button class="back-button" type="button"
                                :disabled="lifecycleHistoryLoading || lifecycleHistory.page <= 1"
                                @click="loadRecordLifecycleHistory(record.recordId, lifecycleHistory.page - 1)">上一页</button>
                              <button class="back-button" type="button"
                                :disabled="lifecycleHistoryLoading || lifecycleHistory.page * lifecycleHistory.pageSize >= lifecycleHistory.total"
                                @click="loadRecordLifecycleHistory(record.recordId, lifecycleHistory.page + 1)">下一页</button>
                            </div>
                          </div>
                        </template>
                      </div>
                    </div>
                  </div>
                  <div v-else class="role-detail-empty model-empty">
                    <strong>当前没有可恢复的已删除记录</strong>
                  </div>
                  <div class="model-editor-footer">
                    <span>共 {{ deletedModelRecords.total }} 条 · 第 {{ deletedModelRecords.page }} 页</span>
                    <div>
                      <button class="back-button" type="button"
                        :disabled="deletedModelRecordsLoading || deletedModelRecords.page <= 1"
                        @click="loadDeletedModelRecords(deletedModelRecords.page - 1)">上一页</button>
                      <button class="back-button" type="button"
                        :disabled="deletedModelRecordsLoading || deletedModelRecords.page * deletedModelRecords.pageSize >= deletedModelRecords.total"
                        @click="loadDeletedModelRecords(deletedModelRecords.page + 1)">下一页</button>
                    </div>
                  </div>
                </template>
              </div>
              <div v-if="modelReleases.length" class="model-release-history">
                <div class="model-fields-heading"><div><strong>已发布版本</strong><span>{{ modelReleases.length }} 个不可变快照</span></div></div>
                <div v-for="release in modelReleases" :key="release.releaseNumber" class="model-release-row">
                  <div><strong>版本 v{{ release.releaseNumber }}</strong><small>源草稿 v{{ release.sourceModelVersion }} · {{ new Date(release.releasedAt).toLocaleString() }}</small></div>
                  <div class="model-release-integrity"><span :class="release.integrityVerified ? 'integrity-valid' : 'integrity-invalid'">{{ release.integrityVerified ? '摘要校验通过' : '完整性异常' }}</span><code :title="release.sqlSha256">{{ release.sqlSha256.slice(0, 16) }}…</code></div>
                  <button class="text-button" type="button"
                    :disabled="modelCrudContractLoading !== null || !release.integrityVerified"
                    @click="loadModelCrudContract(release.releaseNumber)">
                    {{ modelCrudContractLoading === release.releaseNumber ? '生成中…' : 'CRUD API 契约' }}
                  </button>
                  <button class="text-button" type="button"
                    :disabled="runtimeRecordPageLoading || !release.integrityVerified || release.releaseNumber !== latestModelReleaseNumber"
                    @click="openRuntimeRecords(release.releaseNumber)">
                    {{ runtimeRecordPageLoading && runtimeRecordRelease === release.releaseNumber ? '读取中…' : '业务数据' }}
                  </button>
                  <button class="text-button" type="button"
                    :disabled="modelOpenApiPreviewLoading !== null || !release.integrityVerified"
                    @click="loadModelOpenApiPreview(release.releaseNumber)">
                    {{ modelOpenApiPreviewLoading === release.releaseNumber ? '生成中…' : 'OpenAPI 3.1 导出' }}
                  </button>
                  <button class="text-button" type="button"
                    :disabled="modelCrudSourcePreviewLoading !== null || !release.integrityVerified"
                    @click="loadModelCrudSourcePreview(release.releaseNumber)">
                    {{ modelCrudSourcePreviewLoading === release.releaseNumber ? '生成中…' : '源码生成预览' }}
                  </button>
                  <button class="text-button" type="button"
                    :disabled="modelReleaseDdlPlanLoading !== null || !release.integrityVerified"
                    @click="loadModelReleaseDdlPlan(release.releaseNumber)">
                    {{ modelReleaseDdlPlanLoading === release.releaseNumber ? '检查中…' : 'DDL 安装预检' }}
                  </button>
                </div>
                <p class="security-note">发布记录保存完整字段定义与 SQL 摘要，可用于后续迁移审查；发布不会直接创建物理业务表。</p>
              </div>
            </section>
          </div>
          <div v-if="runtimeRecordRelease !== null" class="model-preview-backdrop" role="presentation" @click.self="closeRuntimeRecordWorkbench()">
            <section class="model-preview-dialog runtime-record-dialog" role="dialog" aria-modal="true" aria-labelledby="runtime-record-title">
              <div class="model-preview-heading">
                <div><span class="detail-kicker">RUNTIME CRUD</span><h2 id="runtime-record-title">业务数据 · {{ modelDraftName }}</h2>
                  <p>发布版本 v{{ runtimeRecordRelease }} · 当前页面按服务端 CRUD 权限契约控制字段与操作。</p></div>
                <button class="text-button" type="button" aria-label="关闭业务数据" @click="closeRuntimeRecordWorkbench()">关闭</button>
              </div>
              <div v-if="runtimeRecordError" class="feedback error-feedback" role="alert"><strong>业务数据操作未完成</strong><p>{{ runtimeRecordError }}</p></div>
              <div class="model-fields-heading">
                <div><strong>记录列表</strong><span>{{ runtimeRecordPageLoading ? '正在读取…' : '共 ' + (runtimeRecordPage?.total ?? 0) + ' 条' }}</span></div>
                <button v-if="runtimeCan('CREATE')" class="primary-button" type="button" @click="startRuntimeRecordCreate">新增记录</button>
              </div>
              <form class="model-editor-footer" @submit.prevent="loadRuntimeRecordPage(1)">
                <input v-model="runtimeRecordSearch" type="search" maxlength="100" placeholder="搜索可读取的文本字段…" aria-label="搜索业务记录">
                <button class="back-button" type="submit" :disabled="runtimeRecordPageLoading">搜索</button>
                <button class="text-button" type="button" :disabled="runtimeRecordPageLoading || !runtimeRecordSearch" @click="runtimeRecordSearch = ''; loadRuntimeRecordPage(1)">清除</button>
              </form>
              <div class="table-scroll"><table><thead><tr><th>ID / 版本</th><th v-for="field in runtimeVisibleFields" :key="field.fieldCode">{{ field.fieldName }}</th><th>操作</th></tr></thead>
                <tbody>
                  <template v-for="record in runtimeRecordPage?.records ?? []" :key="String(record.id)">
                  <tr>
                    <td><strong>#{{ record.id }}</strong><small class="muted">v{{ record.version }}</small></td>
                    <td v-for="field in runtimeVisibleFields" :key="field.fieldCode">{{ record[field.fieldCode] === null || record[field.fieldCode] === undefined ? '—' : String(record[field.fieldCode]) }}</td>
                    <td><button v-if="runtimeCan('UPDATE') && runtimeCan('READ')" class="text-button" type="button" @click="startRuntimeRecordEdit(record)">编辑</button><button v-if="runtimeCanDelete" class="text-button danger-text" type="button" :disabled="runtimeRecordDeleteBusy === Number(record.id)" @click="softDeleteRuntimeRecord(record)">{{ runtimeRecordDeleteBusy === Number(record.id) ? '处理中…' : '移入回收站' }}</button><button v-if="modelCrudContract?.relations.length" class="text-button" type="button" @click="toggleRuntimeRecordRelations(record)">{{ runtimeExpandedRelationRecordId === Number(record.id) ? '收起关联' : '查看关联' }}</button><span v-if="!runtimeCan('UPDATE') && !runtimeCanDelete && !modelCrudContract?.relations.length" class="muted">只读</span></td>
                  </tr>
                  <tr v-if="runtimeExpandedRelationRecordId === Number(record.id) && modelCrudContract?.relations.length">
                    <td :colspan="runtimeVisibleFields.length + 2">
                      <div class="security-event-list">
                        <div class="model-fields-heading"><strong>关联记录</strong><span v-if="runtimeRelationDetailsLoading">读取中…</span></div>
                        <div v-for="relation in modelCrudContract.relations" :key="relation.relationCode" class="model-release-row">
                          <strong>{{ relation.relationCode }}</strong>
                          <span v-if="runtimeRelationDetails[record.id + ':' + relation.relationCode]?.targetRecord">
                            {{ Object.entries(runtimeRelationDetails[record.id + ':' + relation.relationCode].targetRecord!).filter(([key]) => !['created_by', 'updated_by', 'created_at', 'updated_at', 'version'].includes(key)).map(([key, value]) => key + ': ' + String(value ?? '—')).join(' · ') }}
                            <button v-if="runtimeRelationDetails[record.id + ':' + relation.relationCode]?.targetRecord?.id" class="text-button" type="button" @click="openRuntimeRelatedRecord(runtimeRelationDetails[record.id + ':' + relation.relationCode])">打开记录</button>
                          </span>
                          <span v-else>{{ runtimeRelationDetailsLoading ? '正在验证关联状态…' : (runtimeRelationDetails[record.id + ':' + relation.relationCode]?.targetRecord?._error ?? '未关联记录') }}</span>
                        </div>
                      </div>
                    </td>
                  </tr>
                  </template>
                  <tr v-if="!runtimeRecordPageLoading && !(runtimeRecordPage?.records.length)"><td :colspan="runtimeVisibleFields.length + 2" class="empty-state">暂无业务记录。若物理业务表尚未完成受控安装，服务端会明确返回不可用原因。</td></tr>
                </tbody>
              </table></div>
              <div v-if="runtimeRecordPage" class="model-editor-footer"><span>第 {{ runtimeRecordPage.page }} 页 · 每页 {{ runtimeRecordPage.pageSize }} 条</span><div>
                <button class="back-button" type="button" :disabled="runtimeRecordPageLoading || runtimeRecordPage.page <= 1" @click="loadRuntimeRecordPage(runtimeRecordPage.page - 1)">上一页</button>
                <button class="back-button" type="button" :disabled="runtimeRecordPageLoading || runtimeRecordPage.page * runtimeRecordPage.pageSize >= runtimeRecordPage.total" @click="loadRuntimeRecordPage(runtimeRecordPage.page + 1)">下一页</button>
              </div></div>
              <form v-if="runtimeRecordEditorOpen" class="runtime-record-editor" @submit.prevent="saveRuntimeRecord">
                <div class="model-fields-heading"><div><strong>{{ runtimeRecordEditing ? '编辑业务记录' : '新增业务记录' }}</strong><span>{{ runtimeRecordEditing ? '版本 v' + runtimeRecordExpectedVersion : '填写有写入权限的字段' }}</span></div></div>
                <label v-for="field in runtimeVisibleFields.filter(runtimeFieldCanWrite)" :key="field.fieldCode">
                  {{ field.fieldName }} <span v-if="!runtimeRecordEditing && field.requiredOnCreate" class="muted">必填</span>
                  <template v-if="modelCrudContract?.relations.some(relation => relation.sourceFieldCode === field.fieldCode)">
                    <div class="model-editor-footer">
                      <input type="search" :value="runtimeRelationSearch[modelCrudContract!.relations.find(relation => relation.sourceFieldCode === field.fieldCode)!.relationCode] ?? ''"
                        placeholder="搜索关联记录…" @input="runtimeRelationSearch = { ...runtimeRelationSearch, [modelCrudContract!.relations.find(relation => relation.sourceFieldCode === field.fieldCode)!.relationCode]: ($event.target as HTMLInputElement).value }"
                        @keydown.enter.prevent="searchRuntimeRelationOptions(modelCrudContract!.relations.find(relation => relation.sourceFieldCode === field.fieldCode)!.relationCode)">
                      <button class="text-button" type="button" :disabled="runtimeRelationOptionsLoading"
                        @click="searchRuntimeRelationOptions(modelCrudContract!.relations.find(relation => relation.sourceFieldCode === field.fieldCode)!.relationCode)">搜索</button>
                    </div>
                    <select :value="String(runtimeRecordValues[field.fieldCode] ?? '')"
                      @change="setRuntimeRecordValue(field.fieldCode, ($event.target as HTMLSelectElement).value)"
                      :disabled="runtimeRelationOptionsLoading || !runtimeRelationOptions[modelCrudContract!.relations.find(relation => relation.sourceFieldCode === field.fieldCode)!.relationCode]"
                      :required="!runtimeRecordEditing && field.requiredOnCreate">
                      <option value="">请选择关联记录…</option>
                      <option v-for="option in runtimeRelationOptions[modelCrudContract!.relations.find(relation => relation.sourceFieldCode === field.fieldCode)!.relationCode]?.options ?? []"
                        :key="String(option.value)" :value="String(option.value)">{{ option.label }} · {{ option.value }}</option>
                    </select>
                    <button v-if="!field.requiredOnCreate && runtimeRecordValues[field.fieldCode] !== null && runtimeRecordValues[field.fieldCode] !== undefined && runtimeRecordValues[field.fieldCode] !== ''"
                      class="text-button" type="button"
                      :disabled="runtimeRecordSaving || runtimeRelationOptionsLoading"
                      @click="setRuntimeRecordValue(field.fieldCode, '')">解除关联</button>
                    <small v-if="!field.requiredOnCreate" class="muted">此关联字段允许为空；解除关联会在保存时提交空值。</small>
                    <button v-if="(runtimeRelationOptions[modelCrudContract!.relations.find(relation => relation.sourceFieldCode === field.fieldCode)!.relationCode]?.page ?? 1) * (runtimeRelationOptions[modelCrudContract!.relations.find(relation => relation.sourceFieldCode === field.fieldCode)!.relationCode]?.pageSize ?? 50) < (runtimeRelationOptions[modelCrudContract!.relations.find(relation => relation.sourceFieldCode === field.fieldCode)!.relationCode]?.total ?? 0)"
                      class="text-button" type="button" :disabled="runtimeRelationOptionsLoading"
                      @click="loadMoreRuntimeRelationOptions(modelCrudContract!.relations.find(relation => relation.sourceFieldCode === field.fieldCode)!.relationCode)">加载更多</button>
                    <small v-if="runtimeRelationOptionsErrors[modelCrudContract!.relations.find(relation => relation.sourceFieldCode === field.fieldCode)!.relationCode]" class="danger-text">
                      {{ runtimeRelationOptionsErrors[modelCrudContract!.relations.find(relation => relation.sourceFieldCode === field.fieldCode)!.relationCode] }}
                    </small>
                  </template>
                  <input v-else-if="field.sourceType === 'STRING' || field.sourceType === 'INTEGER' || field.sourceType === 'DECIMAL' || field.sourceType === 'DATE' || field.sourceType === 'DATETIME'"
                    :value="String(runtimeRecordValues[field.fieldCode] ?? '')" @input="setRuntimeRecordValue(field.fieldCode, ($event.target as HTMLInputElement).value)"
                    :type="field.sourceType === 'INTEGER' || field.sourceType === 'DECIMAL' ? 'number' : field.sourceType === 'DATE' ? 'date' : field.sourceType === 'DATETIME' ? 'datetime-local' : 'text'"
                    :maxlength="field.maxLength ?? undefined" :required="!runtimeRecordEditing && field.requiredOnCreate">
                  <textarea v-else-if="field.sourceType === 'TEXT'" :value="String(runtimeRecordValues[field.fieldCode] ?? '')" @input="setRuntimeRecordValue(field.fieldCode, ($event.target as HTMLTextAreaElement).value)" rows="3" :required="!runtimeRecordEditing && field.requiredOnCreate"></textarea>
                  <input v-else-if="field.sourceType === 'BOOLEAN'" type="checkbox" :checked="runtimeRecordValues[field.fieldCode] === true" @change="setRuntimeRecordValue(field.fieldCode, ($event.target as HTMLInputElement).checked)">
                </label>
                <div class="model-editor-footer"><span>敏感字段仅在具备相应字段权限时显示和提交。</span><div>
                  <button class="back-button" type="button" :disabled="runtimeRecordSaving" @click="closeRuntimeRecordEditor">取消</button>
                  <button class="primary-button" type="submit" :disabled="runtimeRecordSaving">{{ runtimeRecordSaving ? '保存中…' : '保存记录' }}</button>
                </div></div>
              </form>
              <p class="security-note">业务数据 API 仍由服务端独立执行模型权限、行级数据范围、敏感字段权限、版本冲突及字段白名单校验；前端权限仅用于界面呈现。</p>
            </section>
          </div>
          <div v-if="runtimeRelationNavigatorLoading || runtimeRelationNavigator.length" class="model-preview-backdrop" role="presentation" @click.self="closeRuntimeRelationNavigator">
            <section class="model-preview-panel" role="dialog" aria-modal="true" aria-label="关联记录导航">
              <header class="model-preview-header">
                <div><strong>关联记录导航</strong><p v-if="!runtimeRelationNavigator.length">正在读取关联模型与发布契约…</p><nav v-else aria-label="关联导航路径" class="relation-navigator-breadcrumbs"><template v-for="(node, index) in runtimeRelationNavigator" :key="node.modelId + ':' + node.recordId"><button v-if="index < runtimeRelationNavigator.length - 1" class="text-button" type="button" @click="navigateRuntimeRelationAncestor(index)">{{ node.modelName }} #{{ node.recordId }}</button><strong v-else>{{ node.modelName }} #{{ node.recordId }}</strong><span v-if="index < runtimeRelationNavigator.length - 1" aria-hidden="true"> / </span></template></nav><small v-if="runtimeRelationNavigator.length" class="muted">导航层级：{{ runtimeRelationNavigator.length }} / {{ runtimeRelationNavigatorMaxDepth }}</small></div>
                <div class="model-editor-footer">
                  <button v-if="runtimeRelationNavigator.length > 1" class="back-button" type="button" @click="navigateRuntimeRelationAncestor(runtimeRelationNavigator.length - 2)">返回上层</button>
                  <button class="text-button" type="button" @click="closeRuntimeRelationNavigator">关闭</button>
                </div>
              </header>
              <p v-if="runtimeRelationNavigatorLoading" class="muted">正在读取…</p>
              <p v-if="runtimeRelationNavigatorError" class="danger-text">{{ runtimeRelationNavigatorError }}</p>
              <template v-if="runtimeRelationNavigator.length">
                <div class="model-editor-footer">
                  <span class="muted">发布版本 v{{ runtimeRelationNavigator[runtimeRelationNavigator.length - 1].releaseNumber }}</span>
                  <button class="text-button" type="button"
                    :disabled="runtimeRelationEditorLoading || !runtimeRelationNavigator[runtimeRelationNavigator.length - 1].contract.operations.some(item => item.operation === 'UPDATE' && hasPermission(item.requiredPermission))"
                    @click="openRuntimeRelationRecordEditor(runtimeRelationNavigator[runtimeRelationNavigator.length - 1])">
                    {{ runtimeRelationEditorLoading ? '读取编辑数据…' : '编辑此记录' }}
                  </button>
                </div>
                <div class="model-migration-changes">
                  <div v-for="field in runtimeRelationNavigator[runtimeRelationNavigator.length - 1].fields" :key="field.fieldCode" class="model-migration-change">
                    <strong>{{ field.fieldName }}</strong>
                    <span>{{ runtimeRelationNavigator[runtimeRelationNavigator.length - 1].redactedFields.includes(field.fieldCode) ? '已按字段权限隐藏' : runtimeRelationNavigator[runtimeRelationNavigator.length - 1].record[field.fieldCode] === undefined ? '字段不可用' : String(runtimeRelationNavigator[runtimeRelationNavigator.length - 1].record[field.fieldCode] ?? '—') }}</span>
                  </div>
                </div>
                <div v-if="runtimeRelationNavigator[runtimeRelationNavigator.length - 1].relations.length" class="model-migration-changes">
                  <strong>下一层关联</strong>
                  <div v-for="relation in runtimeRelationNavigator[runtimeRelationNavigator.length - 1].relations" :key="relation.relationCode" class="model-migration-change">
                    <span>{{ relation.relationCode }} · 模型 #{{ relation.targetModelId }}</span>
                    <button class="text-button" type="button" :disabled="Boolean(runtimeRelationNavigatorBusy) || runtimeRelationNavigator.length >= runtimeRelationNavigatorMaxDepth" @click="openRuntimeNestedRelation(runtimeRelationNavigator[runtimeRelationNavigator.length - 1], relation)">{{ runtimeRelationNavigatorBusy.endsWith(':' + relation.relationCode) ? '读取中…' : '打开关联记录' }}</button>
                  </div>
                </div>
                <p v-else class="muted">该模型没有配置下一层关联。</p>
              </template>
              <form v-if="runtimeRelationEditor" class="runtime-record-editor" @submit.prevent="saveRuntimeRelationRecord">
                <div class="model-fields-heading">
                  <div><strong>独立编辑关联记录 #{{ runtimeRelationEditor.recordId }}</strong>
                    <span>模型 {{ runtimeRelationEditor.contract.modelCode }} · 发布版本 v{{ runtimeRelationEditor.releaseNumber }} · 记录版本 v{{ runtimeRelationEditor.expectedVersion }}</span>
                    <span v-if="runtimeRelationEditorHasUnsavedChanges()" class="muted">有未保存更改</span>
                  </div>
                  <div class="toolbar-actions">
                    <button v-if="runtimeRelationEditorConflict" class="text-button" type="button" :disabled="runtimeRelationEditorSaving || runtimeRelationEditorLoading" @click="reloadRuntimeRelationRecord">重新加载服务器版本</button>
                    <button class="text-button" type="button" :disabled="runtimeRelationEditorSaving || runtimeRelationEditorLoading" @click="closeRuntimeRelationRecordEditor">关闭编辑</button>
                  </div>
                </div>
                <label v-for="field in runtimeRelationEditorFields" :key="field.fieldCode">
                  {{ field.fieldName }}
                  <template v-if="runtimeRelationEditorRelation(field.fieldCode)">
                    <input type="search" :value="runtimeRelationEditor.relationSearch[runtimeRelationEditorRelation(field.fieldCode)!.relationCode] ?? ''"
                      placeholder="搜索可访问的关联记录…" @input="searchRuntimeRelationEditorOptions(runtimeRelationEditorRelation(field.fieldCode)!.relationCode, ($event.target as HTMLInputElement).value)">
                    <select :value="String(runtimeRelationEditor.values[field.fieldCode] ?? '')"
                      @change="setRuntimeRelationEditorValue(field.fieldCode, ($event.target as HTMLSelectElement).value === '' ? null : ($event.target as HTMLSelectElement).value)">
                      <option v-if="!field.requiredOnCreate" value="">未关联</option>
                      <option v-for="option in runtimeRelationEditor.relationOptions[runtimeRelationEditorRelation(field.fieldCode)!.relationCode]?.options ?? []"
                        :key="String(option.value)" :value="String(option.value)">{{ option.label }}</option>
                    </select>
                    <small v-if="runtimeRelationEditor.relationOptionsLoading[runtimeRelationEditorRelation(field.fieldCode)!.relationCode]" class="muted">正在加载关联选项…</small>
                    <button v-if="(runtimeRelationEditor.relationOptions[runtimeRelationEditorRelation(field.fieldCode)!.relationCode]?.page ?? 1) * (runtimeRelationEditor.relationOptions[runtimeRelationEditorRelation(field.fieldCode)!.relationCode]?.pageSize ?? 50) < (runtimeRelationEditor.relationOptions[runtimeRelationEditorRelation(field.fieldCode)!.relationCode]?.total ?? 0)"
                      class="text-button" type="button" :disabled="runtimeRelationEditor.relationOptionsLoading[runtimeRelationEditorRelation(field.fieldCode)!.relationCode]"
                      @click="loadMoreRuntimeRelationEditorOptions(runtimeRelationEditorRelation(field.fieldCode)!.relationCode)">加载更多</button>
                    <small v-if="runtimeRelationEditor.relationOptionsErrors[runtimeRelationEditorRelation(field.fieldCode)!.relationCode]" class="danger-text">
                      {{ runtimeRelationEditor.relationOptionsErrors[runtimeRelationEditorRelation(field.fieldCode)!.relationCode] }}
                    </small>
                  </template>
                  <input v-else-if="field.sourceType === 'STRING' || field.sourceType === 'INTEGER' || field.sourceType === 'DECIMAL' || field.sourceType === 'DATE' || field.sourceType === 'DATETIME'"
                    :value="String(runtimeRelationEditor.values[field.fieldCode] ?? '')"
                    @input="setRuntimeRelationEditorValue(field.fieldCode, ($event.target as HTMLInputElement).value)"
                    :type="field.sourceType === 'INTEGER' || field.sourceType === 'DECIMAL' ? 'number' : field.sourceType === 'DATE' ? 'date' : field.sourceType === 'DATETIME' ? 'datetime-local' : 'text'"
                    :maxlength="field.maxLength ?? undefined">
                  <textarea v-else-if="field.sourceType === 'TEXT'" :value="String(runtimeRelationEditor.values[field.fieldCode] ?? '')"
                    @input="setRuntimeRelationEditorValue(field.fieldCode, ($event.target as HTMLTextAreaElement).value)" rows="3"></textarea>
                  <input v-else-if="field.sourceType === 'BOOLEAN'" type="checkbox"
                    :checked="runtimeRelationEditor.values[field.fieldCode] === true"
                    @change="setRuntimeRelationEditorValue(field.fieldCode, ($event.target as HTMLInputElement).checked)">
                </label>
                <p v-if="runtimeRelationEditor.contract.relations.length" class="security-note">
                  关联字段使用目标模型独立的可访问选项、搜索和分页；服务端仍会重新校验关联目标的数据范围与字段权限。
                </p>
                <p v-if="runtimeRelationEditorError" :class="runtimeRelationEditorConflict ? 'danger-text' : 'security-note'" role="alert">{{ runtimeRelationEditorError }}</p>
                <div class="model-editor-footer">
                  <span>服务端仍会重新校验模型权限、行级数据范围、字段权限及记录版本。</span>
                  <div>
                    <button class="back-button" type="button" :disabled="runtimeRelationEditorSaving" @click="closeRuntimeRelationRecordEditor">取消</button>
                    <button class="primary-button" type="submit" :disabled="runtimeRelationEditorSaving || !runtimeRelationEditorCanUpdate">
                      {{ runtimeRelationEditorSaving ? '保存中…' : '保存关联记录' }}
                    </button>
                  </div>
                </div>
              </form>
            </section>
          </div>
          <div v-if="modelCrudContract" class="model-preview-backdrop" role="presentation" @click.self="modelCrudContract = null">
            <section class="model-preview-dialog" role="dialog" aria-modal="true" aria-labelledby="model-crud-contract-title">
              <div class="model-preview-heading">
                <div><span class="detail-kicker">READ-ONLY CRUD API CONTRACT</span>
                  <h2 id="model-crud-contract-title">CRUD API 契约预览</h2>
                  <p>{{ modelCrudContract.modelName }} · 发布版本 v{{ modelCrudContract.releaseNumber }}</p>
                </div>
                <button class="text-button" type="button" aria-label="关闭 CRUD API 契约" @click="modelCrudContract = null">关闭</button>
              </div>
              <p class="security-note">此契约来自完整性校验通过的不可变发布快照。当前仅生成接口与字段规范，不会注册运行时 API，也不会读写业务表。</p>
              <div class="model-migration-change">
                <strong>API 基础路径</strong><span>{{ modelCrudContract.basePath }}</span>
                <small>发布 SQL SHA-256：{{ modelCrudContract.releaseSha256 }}</small>
              </div>
              <h3 class="model-migration-subtitle">接口定义</h3>
              <div class="model-migration-changes">
                <div v-for="operation in modelCrudContract.operations" :key="operation.operation" class="model-migration-change">
                  <strong>{{ operation.method }} {{ operation.path }} · {{ operation.operation }}</strong>
                  <span>{{ operation.behavior }}</span><small>权限要求：{{ operation.requiredPermission }}</small>
                </div>
              </div>
              <h3 class="model-migration-subtitle">字段与校验</h3>
              <div class="model-migration-changes">
                <div v-for="field in modelCrudContract.fields" :key="field.fieldCode" class="model-migration-change">
                  <strong>{{ field.fieldName }} · {{ field.fieldCode }}</strong>
                  <span>{{ field.sourceType }} → {{ field.jsonType }} · {{ field.requiredOnCreate ? '创建必填' : '创建可选' }}</span>
                  <small>最大长度：{{ field.maxLength ?? '不适用' }} · 唯一性：{{ field.unique ? '是' : '否' }} · 敏感字段：{{ field.sensitive ? '是' : '否' }} · 格式：{{ field.format || '无' }}</small>
                  <small v-if="field.sensitive">读取权限：{{ field.readPermission }} · 写入权限：{{ field.writePermission }}</small>
                </div>
              </div>
              <h3 class="model-migration-subtitle">关联定义</h3>
              <div v-if="modelCrudContract.relations.length" class="model-migration-changes">
                <div v-for="relation in modelCrudContract.relations" :key="relation.relationCode" class="model-migration-change">
                  <strong>{{ relation.relationCode }}</strong>
                  <span>{{ relation.sourceFieldCode }} → 模型 #{{ relation.targetModelId }}.{{ relation.targetFieldCode }}</span>
                  <small>删除：{{ relation.onDelete }} · 更新：{{ relation.onUpdate }}</small>
                </div>
              </div>
              <p v-else class="security-note">此发布版本没有关联关系。</p>
              <div class="model-migration-warning">
                <p v-for="note in modelCrudContract.notes" :key="note">{{ note }}</p>
              </div>
            </section>
          </div>
          <div v-if="modelOpenApiPreview" class="model-preview-backdrop" role="presentation" @click.self="modelOpenApiPreview = null">
            <section class="model-preview-dialog" role="dialog" aria-modal="true" aria-labelledby="model-openapi-title">
              <div class="model-preview-heading">
                <div><span class="detail-kicker">OPENAPI 3.1.0</span>
                  <h2 id="model-openapi-title">OpenAPI 契约导出</h2>
                  <p>{{ modelOpenApiPreview.modelCode }} · 发布版本 v{{ modelOpenApiPreview.releaseNumber }}</p>
                </div>
                <div class="model-preview-actions">
                  <button class="text-button" type="button" @click="copyModelOpenApiDocument">复制 JSON</button>
                  <button class="text-button" type="button" aria-label="关闭 OpenAPI 预览" @click="modelOpenApiPreview = null">关闭</button>
                </div>
              </div>
              <p class="security-note">文档基于已验证的不可变发布快照生成。它描述预期接口，不代表运行时 CRUD 已启用。</p>
              <div class="model-migration-change">
                <strong>文档 SHA-256</strong>
                <small>{{ modelOpenApiPreview.documentSha256 }}</small>
              </div>
              <pre class="generated-source-code"><code>{{ modelOpenApiPreview.document }}</code></pre>
              <div class="model-migration-warning">
                <p v-for="note in modelOpenApiPreview.notes" :key="note">{{ note }}</p>
              </div>
            </section>
          </div>
          <div v-if="modelCrudSourcePreview" class="model-preview-backdrop" role="presentation" @click.self="modelCrudSourcePreview = null">
            <section class="model-preview-dialog" role="dialog" aria-modal="true" aria-labelledby="model-crud-source-title">
              <div class="model-preview-heading">
                <div><span class="detail-kicker">DETERMINISTIC SOURCE SCAFFOLD</span>
                  <h2 id="model-crud-source-title">CRUD 源码生成预览</h2>
                  <p>{{ modelCrudSourcePreview.modelCode }} · 发布版本 v{{ modelCrudSourcePreview.releaseNumber }}</p>
                </div>
                <button class="text-button" type="button" aria-label="关闭 CRUD 源码预览" @click="modelCrudSourcePreview = null">关闭</button>
              </div>
              <p class="security-note">以下文件由不可变发布快照确定性生成，可审阅后自行集成。不会写入仓库、覆盖现有文件或注册运行时 API。</p>
              <div class="model-migration-change">
                <strong>源版本指纹</strong>
                <small>{{ modelCrudSourcePreview.releaseSha256 }}</small>
              </div>
              <div v-for="source in modelCrudSourcePreview.files" :key="source.fileName" class="model-migration-change">
                <strong>{{ source.fileName }} · {{ source.language }}</strong>
                <small>SHA-256：{{ source.sha256 }}</small>
                <pre class="generated-source-code"><code>{{ source.content }}</code></pre>
              </div>
              <div class="model-migration-warning">
                <p v-for="note in modelCrudSourcePreview.notes" :key="note">{{ note }}</p>
              </div>
            </section>
          </div>
          <div v-if="modelReleaseDdlPlan" class="model-preview-backdrop" role="presentation" @click.self="modelReleaseDdlPlan = null">
            <section class="model-preview-dialog" role="dialog" aria-modal="true" aria-labelledby="model-release-ddl-title">
              <div class="model-preview-heading">
                <div><span class="detail-kicker">READ-ONLY DDL INSTALL PREFLIGHT</span>
                  <h2 id="model-release-ddl-title">首次物理安装预检</h2>
                  <p>{{ modelReleaseDdlPlan.tableName }} · 发布版本 v{{ modelReleaseDdlPlan.releaseNumber }}</p>
                </div>
                <button class="text-button" type="button" aria-label="关闭 DDL 安装预检" @click="modelReleaseDdlPlan = null">关闭</button>
              </div>
              <p class="security-note">此检查只读取发布快照和 PostgreSQL catalog，不会创建表、索引或外键。执行能力仍处于关闭状态。</p>
              <div class="model-migration-changes">
                <div class="model-migration-change">
                  <strong>数据库目标</strong>
                  <span>{{ modelReleaseDdlPlan.databaseName }} · {{ modelReleaseDdlPlan.targetSchema || '未解析 schema' }}</span>
                  <small>Schema CREATE 权限：{{ modelReleaseDdlPlan.schemaCreatePrivilege ? '具备' : '不具备' }}</small>
                </div>
                <div class="model-migration-change">
                  <strong>发布契约</strong>
                  <span>快照摘要：{{ modelReleaseDdlPlan.releaseIntegrityVerified ? '通过' : '失败' }} · SQL 重建：{{ modelReleaseDdlPlan.canonicalSqlVerified ? '一致' : '不一致' }}</span>
                  <small>当前版本：{{ modelReleaseDdlPlan.releaseCurrent ? '是' : '否' }} · 目标表已存在：{{ modelReleaseDdlPlan.sourceTablePresent ? '是' : '否' }}</small>
                </div>
                <div class="model-migration-change">
                  <strong>安装清单指纹</strong>
                  <span>SHA-256 · 绑定数据库、目标 schema、发布摘要及完整 DDL 语句</span>
                  <small><code :title="modelReleaseDdlPlan.installManifestSha256">{{ modelReleaseDdlPlan.installManifestSha256 }}</code></small>
                </div>
              </div>
              <h3 class="model-migration-subtitle">关系依赖</h3>
              <div v-if="modelReleaseDdlPlan.dependencies.length" class="model-migration-changes">
                <div v-for="dependency in modelReleaseDdlPlan.dependencies" :key="dependency.targetModelId" class="model-migration-change">
                  <strong>模型 #{{ dependency.targetModelId }} · {{ dependency.targetTable }}</strong>
                  <span>发布契约：{{ dependency.releaseIntegrityVerified ? '有效' : '无效' }} · 物理表：{{ dependency.physicalTablePresent ? '存在/由本次安装提供' : '不存在' }}</span>
                  <small>{{ dependency.providedByThisPlan ? '当前安装目标' : '外部已安装依赖' }} · {{ dependency.targetReleaseNumber ? '发布版本 v' + dependency.targetReleaseNumber : '无发布版本' }}</small>
                </div>
              </div>
              <p v-else class="security-note">该发布版本没有外部关系依赖。</p>
              <h3 class="model-migration-subtitle">阻断原因</h3>
              <div v-if="modelReleaseDdlPlan.blockers.length" class="model-migration-warning">
                <p v-for="(blocker, index) in modelReleaseDdlPlan.blockers" :key="index">{{ blocker }}</p>
              </div>
              <p v-else class="model-migration-safe">未发现当前预检范围内的结构阻断项。</p>
              <h3 class="model-migration-subtitle">服务端生成的 DDL 清单</h3>
              <div class="model-migration-changes">
                <pre v-for="(statement, index) in modelReleaseDdlPlan.statements" :key="index" class="model-preview-code"><code>{{ statement }}</code></pre>
              </div>
              <p class="security-note">执行可用性：{{ modelReleaseDdlPlan.executionAvailable ? '开放' : '关闭' }}。即使预检条件满足，也不代表已创建物理表。</p>
            </section>
          </div>
          <div v-if="modelMigrationPlan" class="model-preview-backdrop" role="presentation" @click.self="modelMigrationPlan = null">
            <section class="model-preview-dialog" role="dialog" aria-modal="true" aria-labelledby="model-migration-title">
              <div class="model-preview-heading"><div><span class="detail-kicker">SCHEMA MIGRATION PLAN</span><h2 id="model-migration-title">结构变更与迁移风险</h2><p>{{ modelMigrationPlan.tableName }} · 对比发布版本 {{ modelMigrationPlan.fromRelease }} 与草稿 v{{ modelMigrationPlan.draftVersion }}</p></div>
                <button class="text-button" type="button" aria-label="关闭迁移分析" @click="modelMigrationPlan = null">关闭</button></div>
              <p class="security-note">分析基于服务器已保存的草稿；如刚修改字段，请先保存后重新分析。</p>
              <p v-if="modelMigrationPlan.manualReviewRequired" class="model-migration-warning">存在需要人工评审的变更；系统不会自动执行这些操作。</p>
              <p v-else class="model-migration-safe">当前差异仅包含可空新增字段。</p>
              <div v-if="modelMigrationPlan.changes.length" class="model-migration-changes">
                <div v-for="change in modelMigrationPlan.changes" :key="change.operation + ':' + change.fieldCode" class="model-migration-change">
                  <strong>{{ change.fieldCode }}</strong><span>{{ change.operation }} · {{ change.previousType || '—' }} → {{ change.nextType || '—' }}</span><small>{{ change.risk }}：{{ change.explanation }}</small>
                </div>
              </div>
              <p v-else class="security-note">没有检测到字段结构变化。</p>
              <div class="model-preview-actions"><button class="secondary-button" type="button" :disabled="modelMigrationRecording || modelSaving" @click="recordModelMigrationPlan">{{ modelMigrationRecording ? '留档中…' : '保存迁移计划' }}</button></div>
              <h3 class="model-migration-subtitle">迁移计划留档</h3>
              <div v-if="modelMigrationRecords.length" class="model-migration-changes">
                <div v-for="record in modelMigrationRecords" :key="record.id" class="model-migration-change">
                  <strong>记录 #{{ record.id }} · 草稿 v{{ record.targetDraftVersion }}</strong>
                  <span>发布版本 {{ record.fromRelease }} · {{ record.integrityVerified ? '摘要校验通过' : '完整性异常' }}</span>
                  <small>SHA-256：{{ record.planSha256.slice(0, 20) }}…</small>
                  <div class="model-preview-actions">
                    <button class="text-button" type="button" :disabled="modelMigrationPreflightBusy !== null" @click="preflightModelMigration(record.id)">{{ modelMigrationPreflightBusy === record.id ? '检查中…' : '执行前安全预检' }}</button>
                  </div>
                  <div v-if="modelMigrationPreflights[record.id]" class="security-note">
                    <strong>{{ modelMigrationPreflights[record.id].reviewReady ? '审批与版本预检通过' : '预检未通过' }}</strong>
                    <span v-if="modelMigrationPreflights[record.id].blockers.length">{{ modelMigrationPreflights[record.id].blockers.join('；') }}</span>
                    <span>预检证据 SHA-256：{{ modelMigrationPreflights[record.id].preflightSha256.slice(0, 20) }}…</span>
                    <span>有效期至：{{ new Date(modelMigrationPreflights[record.id].expiresAt).toLocaleString() }}</span>
                    <span v-if="!modelMigrationPreflights[record.id].executionEnabled">真实 DDL 执行当前未开放；预检通过不代表已经执行。</span>
                  </div>
                  <div class="model-preview-actions">
                    <button class="text-button" type="button"
                      :disabled="modelMigrationPreflightHistoryBusy !== null"
                      @click="loadModelMigrationPreflightHistory(record.id)">
                      {{ modelMigrationPreflightHistoryBusy === record.id ? '读取历史中…' : '查看预检历史' }}
                    </button>
                  </div>
                  <div v-if="modelMigrationPreflightHistory[record.id]?.length" class="model-migration-changes">
                    <div v-for="evidence in modelMigrationPreflightHistory[record.id]" :key="evidence.id" class="model-migration-change">
                      <strong>预检 #{{ evidence.id }} · {{ evidence.latest ? '最新记录' : '历史记录' }}</strong>
                      <span>{{ evidence.reviewReady ? '预检通过' : '存在阻断项' }} · {{ evidence.integrityVerified ? '快照摘要有效' : '快照完整性异常' }} · {{ evidence.withinValidityWindow ? '记录时间有效' : '已过期或时间异常' }}</span>
                      <small>记录人用户 ID：{{ evidence.recordedBy }} · 记录时间：{{ new Date(evidence.recordedAt).toLocaleString() }}</small>
                      <small>到期：{{ new Date(evidence.expiresAt).toLocaleString() }}</small>
                      <small>SHA-256：{{ evidence.preflightSha256 }}</small>
                      <small v-if="evidence.blockers.length">{{ evidence.blockers.join('；') }}</small>
                    </div>
                    <button v-if="modelMigrationPreflightHistoryHasMore[record.id]"
                      class="text-button" type="button"
                      :disabled="modelMigrationPreflightHistoryBusy !== null"
                      @click="loadModelMigrationPreflightHistory(record.id, true)">
                      {{ modelMigrationPreflightHistoryBusy === record.id ? '读取中…' : '加载更早的预检记录' }}
                    </button>
                  </div>
                  <div v-if="modelMigrationTasks.find(task => task.migrationRecordId === record.id)" class="security-note">
                    <span>任务 #{{ modelMigrationTasks.find(task => task.migrationRecordId === record.id)?.id }} · {{ modelMigrationTasks.find(task => task.migrationRecordId === record.id)?.status }} · SQL 执行关闭</span>
                    <button v-if="modelMigrationTasks.find(task => task.migrationRecordId === record.id)?.status === 'PREPARED'"
                      class="text-button" type="button"
                      :disabled="modelMigrationTaskCancelling !== null"
                      @click="cancelModelMigrationTask(modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id)">
                      {{ modelMigrationTaskCancelling === modelMigrationTasks.find(task => task.migrationRecordId === record.id)?.id ? '取消中…' : '取消任务' }}
                    </button>
                  </div>
                  <div v-if="modelMigrationTasks.find(task => task.migrationRecordId === record.id)?.status === 'PREPARED'">
                    <button class="text-button" type="button"
                      :disabled="modelMigrationTaskManifestBusy !== null"
                      @click="bindModelMigrationTaskInstallManifest(modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id)">
                      {{ modelMigrationTaskManifestBusy === modelMigrationTasks.find(task => task.migrationRecordId === record.id)?.id ? '绑定中…' : '绑定环境化安装清单（不执行）' }}
                    </button>
                  </div>
                  <div v-if="modelMigrationTaskManifestBindings[modelMigrationTasks.find(task => task.migrationRecordId === record.id)?.id || 0]" class="security-note">
                    <strong>安装清单已绑定 · {{ modelMigrationTaskManifestBindings[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id].statementCount }} 条 DDL · {{ modelMigrationTaskManifestBindings[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id].integrityVerified ? '摘要校验通过' : '摘要校验失败' }}</strong>
                    <span>{{ modelMigrationTaskManifestBindings[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id].databaseName }} / {{ modelMigrationTaskManifestBindings[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id].targetSchema }}</span>
                    <small>SHA-256：{{ modelMigrationTaskManifestBindings[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id].installManifestSha256 }}</small>
                    <span>仅固定执行清单，不会运行 SQL。</span>
                  </div>
                  <button v-if="modelMigrationTasks.find(task => task.migrationRecordId === record.id)" class="text-button"
                    type="button" :disabled="modelMigrationTaskEventsBusy !== null"
                    @click="loadModelMigrationTaskEvents(modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id)">
                    {{ modelMigrationTaskEventsBusy === modelMigrationTasks.find(task => task.migrationRecordId === record.id)?.id ? '读取中…' : '查看任务事件' }}
                  </button>
                  <div v-if="modelMigrationTasks.find(task => task.migrationRecordId === record.id)" class="model-preview-actions">
                    <button class="text-button" type="button"
                      :disabled="modelMigrationExecutionAttemptsBusy !== null"
                      @click="loadModelMigrationExecutionAttempts(modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id)">
                      {{ modelMigrationExecutionAttemptsBusy === modelMigrationTasks.find(task => task.migrationRecordId === record.id)?.id ? '读取中…' : '查看执行尝试审计' }}
                    </button>
                    <button v-if="modelMigrationTasks.find(task => task.migrationRecordId === record.id)?.status === 'PREPARED'"
                      class="text-button" type="button"
                      :disabled="modelMigrationExecutionAttemptRecording !== null"
                      @click="recordBlockedModelMigrationExecutionAttempt(modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id)">
                      {{ modelMigrationExecutionAttemptRecording === modelMigrationTasks.find(task => task.migrationRecordId === record.id)?.id ? '记录中…' : '请求执行（仅记录阻断）' }}
                    </button>
                  </div>
                  <div v-if="modelMigrationTasks.find(task => task.migrationRecordId === record.id)
                    && modelMigrationExecutionAttempts[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id]" class="model-migration-changes">
                    <div v-for="attempt in modelMigrationExecutionAttempts[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id]"
                      :key="attempt.id" class="model-migration-change">
                      <strong>执行尝试 #{{ attempt.id }} · {{ attempt.outcome === 'BLOCKED_EXECUTION_DISABLED' ? '已阻断' : attempt.outcome }}</strong>
                      <span>{{ attempt.requestedOperation }} · 操作者用户 ID：{{ attempt.actorUserId }} · {{ new Date(attempt.recordedAt).toLocaleString() }}</span>
                      <small>{{ attempt.reason }}</small>
                      <small>幂等键：{{ attempt.idempotencyKey }}</small>
                    </div>
                    <p v-if="!modelMigrationExecutionAttempts[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id].length"
                      class="security-note">尚无执行尝试记录。</p>
                    <button v-if="modelMigrationExecutionAttemptsHasMore[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id]"
                      class="text-button" type="button" :disabled="modelMigrationExecutionAttemptsBusy !== null"
                      @click="loadModelMigrationExecutionAttempts(modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id, true)">
                      {{ modelMigrationExecutionAttemptsBusy === modelMigrationTasks.find(task => task.migrationRecordId === record.id)?.id ? '读取中…' : '加载更多执行尝试' }}
                    </button>
                  </div>
                  <button v-if="modelMigrationTasks.find(task => task.migrationRecordId === record.id)" class="text-button"
                    type="button" :disabled="modelMigrationTaskInspecting !== null"
                    @click="inspectModelMigrationTask(modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id)">
                    {{ modelMigrationTaskInspecting === modelMigrationTasks.find(task => task.migrationRecordId === record.id)?.id ? '检查中…' : '检查任务安全状态' }}
                  </button>
                  <div v-if="modelMigrationTasks.find(task => task.migrationRecordId === record.id)
                    && modelMigrationTaskInspections[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id]" class="security-event-list">
                    <p>审批独立性：{{ modelMigrationTaskInspections[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id].approvalIndependent ? '通过' : '未通过' }}</p>
                    <p>任务创建者职责分离：{{ modelMigrationTaskInspections[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id].taskCreatorIndependent ? '通过' : '未通过' }}</p>
                    <p>绑定发布契约：{{ modelMigrationTaskInspections[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id].installReleaseNumber
                      ? 'R' + modelMigrationTaskInspections[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id].installReleaseNumber + ' · ' + modelMigrationTaskInspections[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id].installTableName
                      : '无（尚无发布版本）' }}</p>
                    <p v-if="modelMigrationTaskInspections[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id].installReleaseSha256" class="muted">
                      发布 SQL SHA-256：{{ modelMigrationTaskInspections[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id].installReleaseSha256 }}
                    </p>
                    <p>审批有效期：{{ modelMigrationTaskInspections[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id].approvalExpiresAt
                      ? new Date(modelMigrationTaskInspections[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id].approvalExpiresAt!).toLocaleString() : '无有效期限' }}</p>
                  </div>
                  <ul v-if="modelMigrationTasks.find(task => task.migrationRecordId === record.id)
                    && modelMigrationTaskInspections[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id]" class="security-event-list">
                    <li v-for="(blocker, index) in modelMigrationTaskInspections[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id].blockers" :key="index">
                      {{ blocker }}
                    </li>
                  </ul>
                  <ul v-if="modelMigrationTasks.find(task => task.migrationRecordId === record.id) && modelMigrationTaskEvents[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id]" class="security-event-list">
                    <li v-for="event in modelMigrationTaskEvents[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id]" :key="event.id">
                      <strong>{{ event.eventType }}</strong> · {{ event.fromStatus || '—' }} → {{ event.toStatus }} · {{ event.detail }}
                    </li>
                  </ul>
                  <button v-if="modelMigrationTasks.find(task => task.migrationRecordId === record.id)
                    && (modelMigrationTaskEvents[modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id]?.length || 0) === 100"
                    class="text-button" type="button" :disabled="modelMigrationTaskEventsBusy !== null"
                    @click="loadModelMigrationTaskEvents(modelMigrationTasks.find(task => task.migrationRecordId === record.id)!.id, true)">
                    {{ modelMigrationTaskEventsBusy === modelMigrationTasks.find(task => task.migrationRecordId === record.id)?.id ? '读取中…' : '加载更多事件' }}
                  </button>
                  <button v-else-if="modelMigrationPreflights[record.id]?.reviewReady && Date.now() < Date.parse(modelMigrationPreflights[record.id].expiresAt)" class="secondary-button" type="button"
                    :disabled="modelMigrationTaskBusy !== null"
                    @click="prepareModelMigrationTask(record.id)">
                    {{ modelMigrationTaskBusy === record.id ? '准备中…' : '创建迁移任务（不执行 SQL）' }}
                  </button>
                  <template v-if="modelMigrationApprovals.find(item => item.migrationRecordId === record.id)">
                    <span v-if="modelMigrationApprovals.find(item => item.migrationRecordId === record.id)?.decision === 'REJECTED'">已拒绝</span>
                    <span v-else>{{ modelMigrationApprovals.find(item => item.migrationRecordId === record.id)?.valid ? '批准有效' : '批准已失效（版本变化、过期或完整性异常）' }}</span>
                  </template>
                  <div v-else class="model-preview-actions">
                    <button class="secondary-button" type="button" :disabled="modelMigrationDecisionBusy !== null || !record.integrityVerified" @click="decideModelMigration(record.id, 'approve')">{{ modelMigrationDecisionBusy === record.id ? '提交中…' : '批准（24小时）' }}</button>
                    <button class="text-button" type="button" :disabled="modelMigrationDecisionBusy !== null || !record.integrityVerified" @click="decideModelMigration(record.id, 'reject')">拒绝</button>
                  </div>
                </div>
              </div>
              <p v-else class="security-note">尚无迁移计划留档。保存后将生成不可修改的审计快照，不会执行 SQL。</p>
              <h3 class="model-migration-subtitle">可空新增字段 SQL 建议</h3>
              <pre v-if="modelMigrationPlan.safeSqlSuggestions.length" class="model-preview-code"><code>{{ modelMigrationPlan.safeSqlSuggestions.join('\n') }}</code></pre>
              <p v-else class="security-note">当前没有可安全建议的自动追加语句。</p>
              <ul class="model-preview-notes"><li v-for="note in modelMigrationPlan.notes" :key="note">{{ note }}</li></ul>
              <div class="model-preview-actions"><button class="primary-button" type="button" @click="modelMigrationPlan = null">完成</button></div>
            </section>
          </div>
          <div v-if="modelPreview" class="model-preview-backdrop" role="presentation" @click.self="modelPreview = null">
            <section class="model-preview-dialog" role="dialog" aria-modal="true" aria-labelledby="model-preview-title">
              <div class="model-preview-heading"><div><span class="detail-kicker">DDL PREVIEW</span><h2 id="model-preview-title">建表 SQL 预览</h2><p>目标表：{{ modelPreview.tableName }}</p></div>
                <button class="text-button" type="button" aria-label="关闭 SQL 预览" @click="modelPreview = null">关闭</button></div>
              <pre class="model-preview-code"><code>{{ modelPreview.sql }}</code></pre>
              <ul class="model-preview-notes"><li v-for="note in modelPreview.notes" :key="note">{{ note }}</li></ul>
              <div class="model-preview-actions"><button class="secondary-button" type="button" @click="copyModelPreview">复制 SQL</button><button class="primary-button" type="button" @click="modelPreview = null">完成</button></div>
            </section>
          </div>
          <p class="security-note">模型编码和字段编码只允许安全标识符；系统字段不可覆盖；字段数量上限为100。模型编辑需要独立的 developer.model.manage 权限，读取使用 developer.model.read。</p>
        </template>

        <template v-else-if="activeComponent === 'backups'">
          <div class="page-toolbar">
            <div><h2>PostgreSQL 备份与隔离恢复</h2><p>查看备份文件、执行进度与恢复证据。恢复操作只创建隔离目标库，不会覆盖当前业务数据库。</p></div>
            <div class="toolbar-actions">
              <button class="back-button" type="button" :disabled="backupLoading" @click="loadBackupWorkspace">{{ backupLoading ? '正在刷新…' : '刷新状态' }}</button>
              <button class="primary-button" type="button" :disabled="backupBusy" @click="createDatabaseBackup">{{ backupBusy ? '正在提交…' : '执行完整备份' }}</button>
            </div>
          </div>
          <div v-if="backupError" class="feedback error-feedback" role="alert"><strong>备份与恢复操作未完成</strong><p>{{ backupError }}</p></div>
          <div v-if="backupMessage" class="action-success" role="status">{{ backupMessage }}</div>
          <section class="permission-panel alert-center-panel">
            <div class="permission-heading">
              <div><span class="detail-kicker">OPERATIONAL ALERT CENTER</span><h2>{{ operationalAlertMineOnly ? '我的告警待办' : '运维告警中心' }}</h2>
                <p>{{ operationalAlerts.filter(item => item.status !== 'RESOLVED').length }} 条待处理 / 已接手 · {{ operationalAlerts.length }} 条{{ operationalAlertMineOnly ? '分派给当前账号' : '近期记录' }}</p></div>
              <div class="toolbar-actions">
                <button class="back-button" type="button" :disabled="operationalAlertLoading" @click="operationalAlertMineOnly = !operationalAlertMineOnly; loadOperationalAlerts()">{{ operationalAlertMineOnly ? '返回全部告警' : '我的待办' }}</button>
                <button class="back-button" type="button" :disabled="operationalAlertLoading" @click="loadOperationalAlerts">{{ operationalAlertLoading ? '正在刷新…' : '刷新告警' }}</button>
              </div>
            </div>
            <div v-if="operationalAlertError" class="feedback error-feedback" role="alert"><p>{{ operationalAlertError }}</p></div>
            <div v-if="operationalAlertMessage" class="action-success" role="status">{{ operationalAlertMessage }}</div>
            <section class="alert-notification-inbox" aria-label="站内通知">
              <div class="alert-notification-heading">
                <div><strong>通知收件箱</strong><small>{{ operationalAlertNotificationInbox.unreadCount }} 条未读通知</small></div>
                <div class="toolbar-actions">
                  <button class="text-button" type="button" :disabled="operationalAlertNotificationLoading" @click="loadOperationalAlertNotifications">{{ operationalAlertNotificationLoading ? '刷新中…' : '刷新通知' }}</button>
                  <button class="text-button" type="button" :disabled="operationalAlertNotificationBusyId !== null || operationalAlertNotificationInbox.unreadCount === 0" @click="markAllOperationalAlertNotificationsRead">全部标为已读</button>
                </div>
              </div>
              <p v-if="operationalAlertNotificationError" class="alert-notification-error" role="alert">{{ operationalAlertNotificationError }}</p>
              <div v-if="!operationalAlertNotificationInbox.notifications.length && !operationalAlertNotificationLoading" class="alert-notification-empty">暂无通知。负责人指派和 SLA 升级会在这里提醒你。</div>
              <article v-for="notification in operationalAlertNotificationInbox.notifications" :key="notification.id"
                class="alert-notification-item" :class="{ unread: !notification.readAt }">
                <div class="alert-notification-copy">
                  <strong>{{ notification.title }}</strong>
                  <p>{{ notification.message }}</p>
                  <small>{{ formatDate(notification.createdAt) }}<template v-if="notification.relatedAlertId"> · 告警 #{{ notification.relatedAlertId }}</template></small>
                </div>
                <button v-if="!notification.readAt" class="text-button" type="button"
                  :disabled="operationalAlertNotificationBusyId !== null"
                  @click="markOperationalAlertNotificationRead(notification)">
                  {{ operationalAlertNotificationBusyId === notification.id ? '处理中…' : '标为已读' }}
                </button>
                <span v-else class="alert-notification-read">已读</span>
              </article>
            </section>
            <div v-if="operationalAlertMetrics && !operationalAlertMineOnly" class="alert-metrics-grid">
              <div class="alert-metric"><small>待处理</small><strong>{{ operationalAlertMetrics.openCount }}</strong></div>
              <div class="alert-metric"><small>已接手</small><strong>{{ operationalAlertMetrics.acknowledgedCount }}</strong></div>
              <div class="alert-metric"><small>严重未关闭</small><strong>{{ operationalAlertMetrics.criticalCount }}</strong></div>
              <div class="alert-metric"><small>近 30 天告警</small><strong>{{ operationalAlertMetrics.eventsLast30Days }}</strong></div>
              <div class="alert-metric"><small>平均确认耗时</small><strong>{{ operationalAlertDuration(operationalAlertMetrics.averageAcknowledgementMs) }}</strong></div>
              <div class="alert-metric"><small>平均解决耗时</small><strong>{{ operationalAlertDuration(operationalAlertMetrics.averageResolutionMs) }}</strong></div>
            </div>
            <section v-if="!operationalAlertMineOnly" class="alert-performance-panel">
              <div class="alert-performance-heading">
                <div><strong>负责人工作量与 SLA 表现</strong><small>统计最近 30 天已记录的处理动作与 SLA 升级；历史负责人无法确认的旧记录不计入个人归属。</small></div>
                <span>{{ operationalAlertPerformanceLoading ? '正在统计…' : operationalAlertPerformance.length + ' 位负责人' }}</span>
              </div>
              <div v-if="operationalAlertPerformance.length" class="alert-performance-table-wrap">
                <table class="alert-performance-table">
                  <thead><tr>
                    <th>负责人</th><th>当前待处理</th><th>指派/转交次数</th><th>确认 SLA</th><th>解决 SLA</th><th>平均确认</th><th>平均解决</th>
                  </tr></thead>
                  <tbody>
                    <tr v-for="person in operationalAlertPerformance" :key="person.userId">
                      <td><strong>{{ person.displayName || person.username }}</strong><small>{{ person.username }} · #{{ person.userId }}</small></td>
                      <td>{{ person.openWorkloadCount }} 待处理 / {{ person.acknowledgedWorkloadCount }} 已接手</td>
                      <td>{{ person.assignedCount }}</td>
                      <td><strong>{{ operationalAlertPercent(person.acknowledgementSlaCompliancePercent) }}</strong><small>{{ person.acknowledgementSlaMetCount }} 达标 / {{ person.acknowledgementSlaBreachCount }} 逾期</small></td>
                      <td><strong>{{ operationalAlertPercent(person.resolutionSlaCompliancePercent) }}</strong><small>{{ person.resolutionSlaMetCount }} 达标 / {{ person.resolutionSlaBreachCount }} 逾期</small></td>
                      <td>{{ operationalAlertDuration(person.averageAcknowledgementMs) }}</td>
                      <td>{{ operationalAlertDuration(person.averageResolutionMs) }}</td>
                    </tr>
                  </tbody>
                </table>
              </div>
              <p v-else class="alert-notification-empty">{{ operationalAlertPerformanceLoading ? '正在读取负责人统计…' : '最近 30 天暂无可归属到负责人的处理记录。' }}</p>
            </section>
            <div class="alert-filter-bar">
              <input v-model="operationalAlertSearch" type="search" placeholder="搜索事件类型或告警说明" aria-label="搜索告警">
              <select v-model="operationalAlertStatusFilter" aria-label="按告警状态筛选">
                <option value="ACTIVE">仅未关闭</option><option value="OPEN">待处理</option>
                <option value="ACKNOWLEDGED">已接手</option><option value="RESOLVED">已关闭</option><option value="ALL">全部状态</option>
              </select>
              <select v-model="operationalAlertSeverityFilter" aria-label="按严重等级筛选">
                <option value="ALL">全部等级</option><option value="CRITICAL">严重</option>
                <option value="WARNING">警告</option><option value="INFO">提示</option>
              </select>
              <span>{{ filteredOperationalAlerts.length }} / {{ operationalAlerts.length }} 条</span>
            </div>
            <div class="alert-list">
              <article v-for="alert in filteredOperationalAlerts" :key="alert.id" class="alert-row">
                <div class="alert-main">
                  <div class="alert-title-line">
                    <strong>{{ alert.eventType }}</strong>
                    <span class="alert-severity" :class="alert.severity.toLowerCase()">{{ operationalAlertSeverityLabel(alert.severity) }}</span>
                    <span class="alert-status" :class="alert.status.toLowerCase()">{{ operationalAlertStatusLabel(alert.status) }}</span>
                  </div>
                  <p>{{ alert.summary }}</p>
                  <small>首次：{{ formatDate(alert.firstSeenAt) }} · 最近：{{ formatDate(alert.lastSeenAt) }} · 发生 {{ alert.occurrenceCount }} 次</small>
                  <small v-if="alert.acknowledgedAt">确认人 #{{ alert.acknowledgedBy }} · {{ formatDate(alert.acknowledgedAt) }} · {{ alert.acknowledgementNote }}</small>
                  <small v-if="alert.assigneeUserId">负责人 #{{ alert.assigneeUserId }} · 分派于 {{ formatDate(alert.assignedAt) }} · {{ alert.assignmentNote }}</small>
                  <small v-if="alert.slaEscalationCount > 0" class="alert-sla-escalation">SLA 已升级 {{ alert.slaEscalationCount }} 次 · 最近升级 {{ formatDate(alert.lastSlaEscalatedAt) }}</small>
                  <small v-if="alert.resolvedAt">关闭：{{ formatDate(alert.resolvedAt) }} · {{ alert.resolvedBy ? '操作人 #' + alert.resolvedBy : '自动巡检' }} · {{ alert.resolutionReason }}</small>
                </div>
                <div class="alert-actions">
                  <button v-if="alert.status !== 'RESOLVED'" class="text-button" type="button" :disabled="operationalAlertBusyId !== null" @click="assignOperationalAlert(alert)">{{ alert.assigneeUserId ? '转交负责人' : '指派负责人' }}</button>
                  <button v-if="alert.status === 'OPEN'" class="text-button" type="button" :disabled="operationalAlertBusyId !== null" @click="handleOperationalAlert(alert, 'acknowledge')">确认接手</button>
                  <button v-if="alert.status !== 'RESOLVED'" class="text-button" type="button" :disabled="operationalAlertBusyId !== null" @click="handleOperationalAlert(alert, 'resolve')">手动关闭</button>
                  <button class="text-button" type="button" @click="operationalAlertHistoryId === alert.id ? (operationalAlertHistoryId = null, operationalAlertActions = []) : loadOperationalAlertActions(alert.id)">处理历史</button>
                </div>
                <div v-if="operationalAlertAssignmentId === alert.id" class="alert-history alert-assign-form">
                  <strong>{{ alert.assigneeUserId ? '转交告警负责人' : '指派告警负责人' }}</strong>
                  <div class="alert-filter-bar">
                    <input v-model="operationalAlertAssigneeSearch" type="search" maxlength="100" placeholder="搜索姓名或用户名" aria-label="搜索负责人" @keydown.enter.prevent="searchOperationalAlertAssignees">
                    <button class="text-button" type="button" :disabled="operationalAlertAssigneeLoading" @click="searchOperationalAlertAssignees">{{ operationalAlertAssigneeLoading ? '搜索中…' : '搜索' }}</button>
                  </div>
                  <label class="alert-assignee-field">选择负责人
                    <select v-model.number="operationalAlertSelectedAssigneeId">
                      <option :value="null" disabled>请选择启用中的用户</option>
                      <option v-for="candidate in operationalAlertAssigneeCandidates" :key="candidate.id" :value="candidate.id">{{ candidate.displayName }}（{{ candidate.username }} · #{{ candidate.id }}）</option>
                    </select>
                  </label>
                  <label class="alert-assignee-field">分派说明
                    <textarea v-model="operationalAlertAssignmentNote" rows="2" maxlength="500" placeholder="说明交接原因、处理重点或下一步行动"></textarea>
                  </label>
                  <div class="toolbar-actions">
                    <button class="primary-button" type="button" :disabled="operationalAlertBusyId !== null || !operationalAlertSelectedAssigneeId || !operationalAlertAssignmentNote.trim()" @click="submitOperationalAlertAssignment(alert)">{{ operationalAlertBusyId === alert.id ? '正在提交…' : '确认分派' }}</button>
                    <button class="back-button" type="button" :disabled="operationalAlertBusyId !== null" @click="operationalAlertAssignmentId = null">取消</button>
                  </div>
                  <small v-if="!operationalAlertAssigneeLoading && !operationalAlertAssigneeCandidates.length">没有找到符合条件的启用用户，请修改搜索关键词。</small>
                </div>
                <div v-if="operationalAlertHistoryId === alert.id" class="alert-history">
                  <strong>处理记录</strong>
                  <p v-for="entry in operationalAlertActions" :key="entry.id">
                    {{ operationalAlertActionLabel(entry.action) }} · 操作人 #{{ entry.actorUserId }}<span v-if="entry.targetUserId"> · 目标用户 #{{ entry.targetUserId }}</span> · {{ formatDate(entry.createdAt) }}<br>
                    {{ entry.note }}
                  </p>
                  <small v-if="!operationalAlertActions.length">暂无人工处置记录；自动巡检恢复不会伪装成人工操作。</small>
                </div>
              </article>
              <div v-if="!operationalAlertLoading && !filteredOperationalAlerts.length" class="empty-state">{{ operationalAlerts.length ? '没有符合当前筛选条件的告警。' : '当前没有运维告警记录。' }}</div>
            </div>
          </section>
          <section class="permission-panel">
            <div class="permission-heading"><div><span class="detail-kicker">BACKUP ARTIFACTS</span><h2>备份文件</h2><p>{{ backupArtifacts.length }} 个已登记备份 · 按创建时间倒序</p></div></div>
            <div class="table-scroll"><table class="data-table"><thead><tr><th>备份</th><th>类型 / 状态</th><th>文件大小</th><th>SHA-256</th><th>创建时间</th><th>操作</th></tr></thead>
              <tbody>
                <tr v-for="artifact in backupArtifacts" :key="artifact.id">
                  <td><strong>#{{ artifact.id }}</strong><small class="table-subtitle">{{ artifact.storageReference }}</small></td>
                  <td>{{ artifact.backupKind }} · {{ artifact.status }}</td>
                  <td>{{ formatBytes(artifact.sizeBytes) }}</td>
                  <td><code>{{ artifact.sha256.slice(0, 16) }}…</code></td>
                  <td>{{ formatDate(artifact.createdAt) }}</td>
                  <td><div class="toolbar-actions"><button class="text-button" type="button" :disabled="backupBusy" @click="startIsolatedRestore(artifact)">隔离恢复</button><button class="text-button" type="button" @click="loadRestoreReport(artifact.id)">恢复报告</button></div></td>
                </tr>
                <tr v-if="!backupLoading && backupArtifacts.length === 0"><td colspan="6" class="empty-state">暂无备份文件。可以通过“执行完整备份”创建第一份备份。</td></tr>
              </tbody>
            </table></div>
          </section>
          <section class="permission-panel">
            <div class="permission-heading">
              <div><span class="detail-kicker">RETENTION POLICY PREVIEW</span><h2>备份保留策略</h2>
                <p>调整保存期限和每种类型的保留数量，先预览影响范围，不会直接删除文件。</p></div>
              <button class="back-button" type="button" :disabled="retentionPlanLoading" @click="loadRetentionPlan">{{ retentionPlanLoading ? '正在评估…' : '重新评估' }}</button>
            </div>
            <div class="model-workspace retention-controls">
              <label>最小保存天数
                <input v-model.number="retentionMinimumAgeDays" type="number" min="1" max="3650" step="1" />
              </label>
              <label>每种类型保留最新数量
                <input v-model.number="retentionLatestPerKind" type="number" min="1" max="100" step="1" />
              </label>
            </div>
            <div v-if="retentionPlan" class="model-workspace">
              <div class="security-note">备份总数 {{ retentionPlan.totalArtifacts }} 份 · 本次展示 {{ retentionPlan.returnedArtifacts }} 份 · 其中 {{ retentionPlan.eligibleCandidateCount }} 份满足候选条件 · 评估时间 {{ formatDate(retentionPlan.evaluatedAt) }}</div>
              <div class="table-scroll"><table class="data-table"><thead><tr><th>备份</th><th>类型</th><th>创建时间</th><th>文件校验</th><th>归档检查</th><th>恢复历史</th><th>评估</th></tr></thead><tbody>
                <tr v-for="candidate in retentionPlan.candidates" :key="'retention-' + candidate.artifactId">
                  <td>#{{ candidate.artifactId }}<small class="table-subtitle">{{ formatBytes(candidate.sizeBytes) }}</small></td>
                  <td>{{ candidate.backupKind }} · 第 {{ candidate.retentionRank }} 新</td>
                  <td>{{ formatDate(candidate.createdAt) }}</td>
                  <td>{{ candidate.latestVerificationStatus || '无记录' }}</td>
                  <td>{{ candidate.latestArchiveStatus || '无记录' }}</td>
                  <td>{{ candidate.restoreExecutionCount }}</td>
                  <td><strong>{{ candidate.eligible ? '候选' : '保留' }}</strong><small class="table-subtitle">{{ ({ KEEP_LATEST: '保留最新份数', MINIMUM_AGE_NOT_REACHED: '未达到最小保存期', NOT_ATTESTED: '缺少完整性见证', VERIFICATION_NOT_MATCH: '文件校验未匹配', ARCHIVE_NOT_VALID: '归档检查未通过', RESTORE_HISTORY_EXISTS: '存在恢复历史', UNSUPPORTED_STORAGE: '暂不支持该存储类型', ELIGIBLE_PREVIEW_ONLY: '满足预览条件', FILE_CONTENT_MISMATCH: '文件内容或大小与见证清单不一致', FILE_UNAVAILABLE: '文件缺失、不可读或路径不安全' } as Record<string, string>)[candidate.reason] || candidate.reason }}</small></td>
                </tr>
                <tr v-if="retentionPlan.candidates.length === 0"><td colspan="7" class="empty-state">暂无备份记录，暂时没有可评估的保留对象。</td></tr>
              </tbody></table></div>
              <p class="security-note">{{ retentionPlan.safetyNote }}</p>
            </div>
            <p v-else class="security-note">保留策略评估暂不可用，请重试或检查读取权限。</p>
          </section>
          <section class="permission-panel">
            <div class="permission-heading">
              <div><span class="detail-kicker">QUARANTINE DELETION SAFETY</span><h2>隔离删除安全巡检</h2>
                <p>只读展示物理删除执行、自动对账和人工复核积压；此面板不会触发文件删除或状态变更。</p></div>
              <button class="back-button" type="button" :disabled="quarantineObservabilityLoading" @click="loadQuarantineDeletionObservability">{{ quarantineObservabilityLoading ? '正在刷新…' : '刷新巡检' }}</button>
            </div>
            <p v-if="quarantineObservabilityError" class="security-note">部分巡检数据不可用：{{ quarantineObservabilityError }}</p>
            <div v-if="quarantineReconciliationStatus" class="model-workspace">
              <div class="security-note">待处理执行 {{ quarantineReconciliationStatus.pendingExecutions }} · 心跳超时候选 {{ quarantineReconciliationStatus.staleHeartbeatCandidates }} · 待人工复核 {{ quarantineReconciliationStatus.awaitingManualReview }} · 最旧心跳 {{ formatDate(quarantineReconciliationStatus.oldestPendingHeartbeat) }}</div>
              <div class="security-note">暂存目录：{{ quarantineReconciliationStatus.stagedFileInventory.available ? '可检查' : '不可检查' }} · 条目 {{ quarantineReconciliationStatus.stagedFileInventory.totalEntries }} · 格式异常 {{ quarantineReconciliationStatus.stagedFileInventory.malformedEntries }} · 不安全条目 {{ quarantineReconciliationStatus.stagedFileInventory.unsafeEntries }} · 最旧条目年龄 {{ Math.floor(quarantineReconciliationStatus.stagedFileInventory.oldestAgeMillis / 3600000) }} 小时</div>
              <div class="security-note">待复核分类：原文件匹配 {{ quarantineReconciliationStatus.originalMatch }} · 原文件不匹配 {{ quarantineReconciliationStatus.originalMismatch }} · 暂存匹配 {{ quarantineReconciliationStatus.stagedMatch }} · 暂存不匹配 {{ quarantineReconciliationStatus.stagedMismatch }} · 副本歧义 {{ quarantineReconciliationStatus.ambiguousCopies }} · 文件缺失 {{ quarantineReconciliationStatus.missingFiles }} · 不安全/不可用 {{ quarantineReconciliationStatus.unsafeOrUnavailable }} · 未分类 {{ quarantineReconciliationStatus.unclassified }}</div>
            </div>
            <div v-else class="security-note">当前账户可能不具备全平台巡检数据范围，或巡检接口暂不可用。</div>
            <div class="table-scroll"><table class="data-table"><thead><tr><th>删除申请</th><th>隔离 / 备份</th><th>状态</th><th>申请时间</th><th>批准 / 执行</th></tr></thead><tbody>
              <tr v-for="request in quarantineDeletionRequests" :key="'deletion-request-' + request.id">
                <td>#{{ request.id }}<small class="table-subtitle">评估 #{{ request.evaluationId ?? '—' }}</small></td>
                <td>隔离 #{{ request.quarantineId }} · 备份 #{{ request.artifactId }}</td>
                <td>{{ request.status }}</td><td>{{ formatDate(request.requestedAt) }}</td>
                <td>{{ request.approvedBy ? '批准人 #' + request.approvedBy : '未批准' }}<small class="table-subtitle">{{ request.executedExecutionId ? '执行 #' + request.executedExecutionId : '尚未执行' }}</small></td>
              </tr>
              <tr v-if="!quarantineDeletionRequests.length"><td colspan="5" class="empty-state">暂无隔离删除申请，或当前账户无法读取申请记录。</td></tr>
            </tbody></table></div>
            <div class="permission-heading"><div><span class="detail-kicker">MANUAL EVIDENCE REVIEW</span><h3>待人工复核队列</h3><p>仅展示失败执行的恢复证据与服务端建议；复核动作仍需独立审核人通过受保护的服务端接口提交。</p></div></div>
            <div v-if="quarantineReviewQueueSummary" class="security-note">
              待复核 {{ quarantineReviewQueueSummary.totalPending }} · 原文件匹配 {{ quarantineReviewQueueSummary.presentMatch }} · 原文件不匹配 {{ quarantineReviewQueueSummary.presentMismatch }} · 暂存匹配 {{ quarantineReviewQueueSummary.stagedMatch }} · 暂存不匹配 {{ quarantineReviewQueueSummary.stagedMismatch }} · 双副本歧义 {{ quarantineReviewQueueSummary.ambiguousCopies }} · 缺失 {{ quarantineReviewQueueSummary.missing }} · 路径不安全 {{ quarantineReviewQueueSummary.unsafePath }} · 不可用 {{ quarantineReviewQueueSummary.unavailable }} · 未分类 {{ quarantineReviewQueueSummary.unclassified }}
            </div>
            <div class="table-scroll"><table class="data-table"><thead><tr><th>失败执行</th><th>文件证据</th><th>摘要 / 大小</th><th>重试资格</th><th>建议处置</th></tr></thead><tbody>
              <tr v-for="review in quarantinePendingReviews" :key="'pending-review-' + review.executionId">
                <td>#{{ review.executionId }}<small class="table-subtitle">申请 #{{ review.deletionRequestId }} · 隔离 #{{ review.quarantineId }} · 备份 #{{ review.artifactId }}</small><small class="table-subtitle">{{ review.errorCode }}</small></td>
                <td>{{ review.recoveryAssessment || 'UNCLASSIFIED' }}<small class="table-subtitle">{{ formatDate(review.checkedAt) }}</small></td>
                <td>期望 {{ review.expectedSha256.slice(0, 12) }}…<small class="table-subtitle">{{ formatBytes(review.expectedSizeBytes) }}</small><small class="table-subtitle">现场 {{ review.observedSha256 ? review.observedSha256.slice(0, 12) + '…' : '无摘要' }} · {{ review.observedSizeBytes === null ? '未知大小' : formatBytes(review.observedSizeBytes) }}</small></td>
                <td>{{ review.retryEligible ? '满足初步条件，仍需独立审批' : '禁止重试' }}</td><td>{{ review.recommendedAction }}</td>
              </tr>
              <tr v-if="!quarantinePendingReviews.length"><td colspan="5" class="empty-state">当前数据范围内没有待人工复核记录。</td></tr>
            </tbody></table></div>
            <div class="permission-heading"><div><span class="detail-kicker">MANUAL REVIEW HISTORY</span><h3>人工复核历史</h3></div></div>
            <div class="table-scroll"><table class="data-table"><thead><tr><th>复核</th><th>执行 / 隔离</th><th>结论</th><th>审核人</th><th>时间</th><th>原因</th></tr></thead><tbody>
              <tr v-for="review in quarantineReviewHistory" :key="'review-history-' + review.id">
                <td>#{{ review.id }}</td><td>#{{ review.executionId }} / #{{ review.quarantineId }}</td>
                <td>{{ review.disposition }}</td><td>#{{ review.reviewedBy }}</td><td>{{ formatDate(review.reviewedAt) }}</td><td>{{ review.reason }}</td>
              </tr>
              <tr v-if="!quarantineReviewHistory.length"><td colspan="6" class="empty-state">暂无人工复核历史。</td></tr>
            </tbody></table></div>
            <div class="table-scroll"><table class="data-table"><thead><tr><th>执行</th><th>状态</th><th>恢复证据</th><th>校验时间</th><th>错误代码</th></tr></thead><tbody>
              <tr v-for="execution in quarantineDeletionExecutions" :key="'deletion-execution-' + execution.id">
                <td>#{{ execution.id }}<small class="table-subtitle">申请 #{{ execution.deletionRequestId }} · 备份 #{{ execution.artifactId }}</small></td>
                <td>{{ execution.status }}</td><td>{{ execution.recoveryAssessment || '尚未生成' }}<small class="table-subtitle">{{ execution.recoveryObservedSizeBytes === null ? '—' : formatBytes(execution.recoveryObservedSizeBytes) }}</small></td>
                <td>{{ formatDate(execution.recoveryCheckedAt) }}</td><td>{{ execution.errorCode || '—' }}</td>
              </tr>
              <tr v-if="!quarantineDeletionExecutions.length"><td colspan="5" class="empty-state">暂无物理删除执行记录，或当前账户无法读取记录。</td></tr>
            </tbody></table></div>
            <div class="table-scroll"><table class="data-table"><thead><tr><th>巡检轮次</th><th>结果</th><th>耗时</th><th>恢复 / 失败</th><th>暂存清理</th><th>执行时间</th></tr></thead><tbody>
              <tr v-for="run in quarantineReconciliationRuns" :key="'reconciliation-run-' + run.id">
                <td>#{{ run.id }}</td><td>{{ run.outcome }}<small class="table-subtitle">{{ run.errorCode || '—' }}</small></td>
                <td>{{ run.durationMs }} ms</td><td>{{ run.recoveredExecutions }} / {{ run.failedExecutions }}</td>
                <td>{{ run.stagedDeleted }} 已清理 · {{ run.stagedPreserved }} 保留 · {{ run.stagedCleanupFailures }} 失败</td>
                <td>{{ formatDate(run.completedAt) }}</td>
              </tr>
              <tr v-if="!quarantineReconciliationRuns.length"><td colspan="6" class="empty-state">暂无自动对账历史，或当前账户无法读取全平台记录。</td></tr>
            </tbody></table></div>
          </section>
          <div class="model-workspace">
            <section class="permission-panel">
              <div class="permission-heading"><div><span class="detail-kicker">BACKUP EXECUTIONS</span><h2>备份执行历史</h2><p>进度阶段、最后心跳和执行耗时</p></div></div>
              <div class="table-scroll"><table class="data-table"><thead><tr><th>任务</th><th>状态 / 阶段</th><th>最后心跳</th><th>心跳年龄</th><th>耗时</th><th>详情</th></tr></thead><tbody>
                <tr v-for="execution in backupExecutions" :key="execution.executionId"><td>#{{ execution.executionId }}<small class="table-subtitle">{{ execution.backupArtifactId ? '备份 #' + execution.backupArtifactId : '尚未生成文件' }}</small></td>
                  <td>{{ executionStatusLabel(execution.status) }} · {{ execution.progressStage }}</td><td>{{ execution.lastHeartbeatAt ? formatDate(execution.lastHeartbeatAt) : '—' }}</td>
                  <td>{{ execution.heartbeatAgeMs === null ? '—' : Math.floor(execution.heartbeatAgeMs / 1000) + ' 秒' }}</td>
                  <td>{{ execution.durationMs === null ? '进行中' : (execution.durationMs / 1000).toFixed(1) + ' 秒' }}</td>
                  <td><button class="text-button" type="button" @click="selectedBackupExecutionId = selectedBackupExecutionId === execution.executionId ? null : execution.executionId; selectedRestoreExecutionId = null">详情</button></td></tr>
                <tr v-if="!backupLoading && backupExecutions.length === 0"><td colspan="6" class="empty-state">暂无备份执行记录。</td></tr>
              </tbody></table></div>
            </section>
            <section class="permission-panel">
              <div class="permission-heading"><div><span class="detail-kicker">RESTORE EXECUTIONS</span><h2>恢复执行历史</h2><p>恢复阶段、验证状态与心跳</p></div></div>
              <div class="table-scroll"><table class="data-table"><thead><tr><th>任务</th><th>状态 / 阶段</th><th>目标数据库</th><th>验证</th><th>心跳年龄</th><th>详情</th></tr></thead><tbody>
                <tr v-for="execution in restoreExecutions" :key="execution.executionId"><td>#{{ execution.executionId }}<small class="table-subtitle">备份 #{{ execution.backupArtifactId }}</small></td>
                  <td>{{ executionStatusLabel(execution.status) }} · {{ execution.progressStage }}</td><td><code>{{ execution.targetDatabase }}</code></td>
                  <td>{{ execution.verificationStatus || '尚未验证' }}<small v-if="execution.verifiedTableCount !== null" class="table-subtitle">{{ execution.verifiedTableCount }} 张表</small></td>
                  <td>{{ execution.heartbeatAgeMs === null ? '—' : Math.floor(execution.heartbeatAgeMs / 1000) + ' 秒' }}</td>
                  <td><button class="text-button" type="button" @click="selectedRestoreExecutionId = selectedRestoreExecutionId === execution.executionId ? null : execution.executionId; selectedBackupExecutionId = null">详情</button></td></tr>
                <tr v-if="!backupLoading && restoreExecutions.length === 0"><td colspan="6" class="empty-state">暂无恢复执行记录。</td></tr>
              </tbody></table></div>
            </section>
          </div>
          <section v-if="selectedBackupExecution || selectedRestoreExecution" class="permission-panel">
            <div class="permission-heading"><div><span class="detail-kicker">EXECUTION DETAILS</span><h2>任务详情</h2></div><button class="text-button" type="button" @click="selectedBackupExecutionId = null; selectedRestoreExecutionId = null">关闭</button></div>
            <template v-if="selectedBackupExecution">
              <strong>备份任务 #{{ selectedBackupExecution.executionId }} · {{ executionStatusLabel(selectedBackupExecution.status) }}</strong>
              <p class="security-note">{{ selectedBackupExecution.detail || '暂无附加执行详情。' }}</p>
              <p class="security-note">开始：{{ formatDate(selectedBackupExecution.startedAt) }} · 结束：{{ selectedBackupExecution.completedAt ? formatDate(selectedBackupExecution.completedAt) : '尚未结束' }}</p>
            </template>
            <template v-else-if="selectedRestoreExecution">
              <strong>恢复任务 #{{ selectedRestoreExecution.executionId }} · {{ executionStatusLabel(selectedRestoreExecution.status) }}</strong>
              <p class="security-note">{{ selectedRestoreExecution.detail || '暂无附加执行详情。' }}</p>
              <p class="security-note">开始：{{ formatDate(selectedRestoreExecution.startedAt) }} · 结束：{{ selectedRestoreExecution.completedAt ? formatDate(selectedRestoreExecution.completedAt) : '尚未结束' }}</p>
              <p class="security-note">验证详情：{{ selectedRestoreExecution.verificationDetail || '尚无验证详情。' }}</p>
              <p class="security-note">Flyway 版本：{{ selectedRestoreExecution.verifiedMigrationVersion || '—' }} · 已验证表数：{{ selectedRestoreExecution.verifiedTableCount ?? '—' }}</p>
            </template>
          </section>
          <section v-if="restoreReportArtifactId !== null" class="permission-panel">
            <div class="permission-heading"><div><span class="detail-kicker">RESTORE EVIDENCE</span><h2>备份 #{{ restoreReportArtifactId }} 的恢复报告</h2></div><button class="text-button" type="button" @click="restoreReport = null; restoreReportArtifactId = null">关闭</button></div>
            <p v-if="restoreReportLoading" class="security-note">正在读取恢复证据…</p>
            <template v-else-if="restoreReport">
              <p class="security-note">{{ restoreReport.evidenceInterpretation }}</p>
              <div v-for="execution in restoreReport.restoreExecutions" :key="execution.id" class="model-migration-change">
                <strong>恢复任务 #{{ execution.id }} · {{ executionStatusLabel(execution.status) }}</strong>
                <span>{{ execution.progressStage }} · {{ execution.verificationStatus || '未完成验证' }} · {{ execution.durationMs === null ? '耗时未知' : (execution.durationMs / 1000).toFixed(1) + ' 秒' }}</span>
                <small>目标数据库：{{ execution.targetDatabase }} · 心跳年龄：{{ execution.heartbeatAgeMs === null ? '—' : Math.floor(execution.heartbeatAgeMs / 1000) + ' 秒' }}</small>
                <p v-if="execution.failureDiagnosis" class="model-migration-warning">{{ execution.failureDiagnosis.category }}<span v-if="execution.failureDiagnosis.affectedTable">（数据表：{{ execution.failureDiagnosis.affectedTable }}）</span><span v-if="execution.failureDiagnosis.mismatchType"> · {{ execution.failureDiagnosis.mismatchType }}</span>：{{ execution.failureDiagnosis.recommendedAction }}</p>
                <small v-if="execution.verificationDetail">{{ execution.verificationDetail }}</small>
                <div v-if="execution.verificationChecks?.length" class="table-scroll">
                  <table class="data-table"><thead><tr><th>检查项</th><th>结果</th><th>详情</th></tr></thead><tbody>
                    <tr v-for="(check, index) in execution.verificationChecks" :key="execution.id + '-' + index">
                      <td>{{ check.table || check.name }}</td><td>{{ check.status }}</td>
                      <td>{{ check.detail || (check.rowCountMatches === undefined ? '—' : '行数 ' + check.baselineRowCount + ' → ' + check.restoredRowCount + '；内容摘要 ' + (check.sha256Matches === null ? '不可用' : check.sha256Matches ? '一致' : '不一致')) }}</td>
                    </tr>
                  </tbody></table>
                </div>
              </div>
              <p v-if="!restoreReport.restoreExecutions.length" class="security-note">该备份尚无恢复执行记录。</p>
            </template>
          </section>
          <p class="security-note">安全提示：完整备份和隔离恢复均受服务端权限、完整性证据与数据库状态检查约束。心跳年龄只表示最后一次进度更新距今多久，不代表系统已经判定任务失效。</p>
        </template>
        <div v-else class="placeholder-card">
          <span class="placeholder-icon">◇</span><h2>{{ title }}模块正在建设</h2>
          <p>该模块尚未接入完整业务流程，当前不会展示虚假的功能入口。</p>
          <button type="button" class="back-button" @click="navigateToComponent('overview')">返回总览</button>
        </div>
      </section>
    </main>
  </div>
</template>
