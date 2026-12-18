import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { StyleProvider } from '@ant-design/cssinjs'
import './index.css'
import App from './App'
import { i18nReady } from './i18n'
import { getToken } from './api/request'
import { preloadPage } from './router/lazyPages'

// Give locale imports the first network slots before preloading the current route.
queueMicrotask(() => {
  const path = window.location.pathname
  if (path !== '/setup') preloadPage(getToken() ? path : '/login')
})
// CSS-in-JS injection order lets index.css override equal-specificity rules without !important (§2.2-C5).
// hashPriority:'low' wraps the Ant Design runtime hash in :where(), so it adds no specificity.
// @ant-design/cssinjs 2.1.2 hard-codes prepend:'queue' in useStyleRegister.js, without a StyleProvider setting.
// Runtime styles enter the head before index.css, so equal-specificity index.css rules win by source order.
i18nReady.catch((error) => {
  console.error('i18n initialization failed; rendering with bundled fallback strings', error);
}).then(() => {
  createRoot(document.getElementById('root')!).render(
    <StrictMode>
      <StyleProvider hashPriority="low">
        <App />
      </StyleProvider>
    </StrictMode>,
  )
})
