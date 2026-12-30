export function safeText(message = '') {
    return /https?:\/\/|magnet:|[?&]\w+=|authorization|password|passwd|cookie|secret|token|sendkey|api[-_ ]?key|signature|sign\s*[=:]|bearer |密钥|密码|令牌|响应|response|body\s*[=:]|[{}<>\r\n]|\[\s*["\[]/i.test(message)
        ? '[敏感内容或响应已隐藏]' : message
}

export function logEntry(entry) {
    const text = safeText(entry.message)
    const context = entry.loggerName + ' ' + text
    const stage = /RSS/i.test(context) ? 'RSS' : /CLEANUP|清理/i.test(context) ? '清理'
        : /MESSAGE|ServerChan|消息|通知|推送/i.test(context) ? '消息'
        : /COPY|上传|复制|OpenList/i.test(context) ? '上传'
        : /DOWNLOAD|qB|torrent|下载|重命名/i.test(context) ? '下载' : '其他'
    const outcome = /结果=(HTTP|TIMEOUT|NETWORK|PARSE|ERROR)/.test(text) ? '来源失败'
        : text.includes('结果=EMPTY') ? '合法空源'
        : /结果=(无新集|FILTERED)/.test(text) ? '无新增' : ''
    return {level: entry.level, text, stage, outcome}
}
