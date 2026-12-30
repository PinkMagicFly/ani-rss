export const stages = {DOWNLOAD: '下载', COPY: '上传', MESSAGE: '消息', CLEANUP: '清理', REVIEW: '逐集核对'}
export const actions = {retryUpload: '重试上传', continueUpload: '继续查询', resendMessage: '重发消息'}
const statuses = {READY: '未提交', CLAIMED: '准备中', INTENT: '提交中', ACCEPTED: '已受理',
    UNKNOWN: '待确认', SUCCEEDED: '已完成', CANCELLED: '已取消', FAILED: '明确失败', SKIP: '已跳过',
    WAIT: '等待资源', REVIEW: '待确认', DEFERRED: '暂缓', OUTSIDE: '越界待确认'}

export function status(task) {
    if (task.kind === 'CLEANUP') {
        if (task.file && needsSeedingReview(task.file)) return '做种待核对'
        if (task.error === '人工保留') return '人工保留'
        if (task.status === 'UNKNOWN') return '清理暂停'
        if (task.status === 'READY') return '等待清理'
    }
    if (task.kind === 'COPY') {
        if (task.status === 'SUCCEEDED') return '上传成功'
        if (task.external && ['UNKNOWN', 'ACCEPTED'].includes(task.status)) {
            if (/查询|未找到/.test(task.error)) return '查询失败'
            return task.status === 'UNKNOWN' ? '查询暂停' : '复制中'
        }
        if (task.status === 'UNKNOWN') return task.action === 'retryUpload' ? '未提交' : '提交未知'
    }
    if (task.kind === 'MESSAGE' && task.error) return task.error === '消息已关闭' ? task.error : '消息失败'
    if (task.kind === 'DOWNLOAD' && task.status === 'UNKNOWN') return '提交未知'
    return statuses[task.status] || '待核对'
}

// The API grants a single operation. Never infer permission from a hash or from an error message.
export function permitted(task) {
    if (task.status !== 'UNKNOWN' || !task.id) return false
    if (task.kind === 'MESSAGE') return task.action === 'resendMessage'
    if (task.kind !== 'COPY' || !task.hash) return false
    return task.external ? task.action === 'continueUpload' : task.action === 'retryUpload'
}

export function canConfirm(task) {
    const file = task.file
    if (task.kind !== 'COPY' || !file?.identity || !file.destination || task.target !== file.destination) return false
    return (file.upload === 'UNKNOWN' && (task.status === 'FAILED' || (task.status === 'UNKNOWN' && !task.external)))
        || (file.upload === 'CANCELLED' && task.status === 'CANCELLED')
}

export function retentionHours(ani) {
    return Math.max(2, ani?.autoDeleteLocalFilesHours || 2)
}

function needsSeedingReview(file) {
    if (!file.pause) return false
    try {
        return JSON.parse(file.pause)?.phase === 'REVIEW'
    } catch {
        return true
    }
}

export function cleanupText(file, ani, mode) {
    if (file.status === 'SUCCEEDED') return '清理已完成'
    if (needsSeedingReview(file)) return '未能确认是谁暂停了任务，自动清理已暂停。请在 qB 检查做种状态。'
    if (file.status === 'UNKNOWN') return file.reason || '清理暂停，待核对'
    const due = file.earliest && Math.max(file.earliest + (retentionHours(ani) - 2) * 3600000, file.next || 0)
    const reason = mode !== 'NORMAL' ? '恢复模式暂停清理' : !ani?.autoDeleteLocalFilesEnable || !ani.upload
        ? '上传或清理关闭，保留本地' : !due ? '等待本集全部文件确认' : '到期仍需核对占用与文件身份'
    return due ? '最早清理 ' + new Date(due).toLocaleString() + ' · ' + reason : reason
}

function sourceName(ani, source) {
    if (!source) return '未记录来源'
    if (source === ani?.sourceId) return '主源'
    const backup = ani?.standbyRssList?.find(item => item.sourceId === source)
    return backup ? '备源 ' + backup.label : source
}

export function taskRows(tasks, files, history, subscriptions) {
    const titles = new Map(subscriptions.map(item => [item.id, item]))
    const attachments = new Map(files.map(file => [file.copy, file]))
    const copies = new Map()
    const rows = tasks.map(task => {
        const ani = titles.get(task.subscription)
        const file = task.kind === 'COPY' ? attachments.get(task.id) : undefined
        const row = {...task, ani, file, title: ani?.title || task.subscription, source: sourceName(ani, task.sourceId)}
        if (file) copies.set(file.copy, row)
        return row
    })
    for (const file of files) {
        if (!file.cleanup) continue
        const task = copies.get(file.copy)
        rows.push({id: file.cleanup, kind: 'CLEANUP', file, status: file.status, error: file.reason, next: file.next,
            title: task?.title || file.subscription, ani: task?.ani, source: task?.source, hash: file.hash,
            episode: task?.episode, season: file.season, target: file.source})
    }
    for (const ani of subscriptions) {
        for (const issue of ani.progressIssues || []) {
            rows.push({kind: 'REVIEW', ani, title: ani.title, season: ani.season, episode: issue.number,
                type: issue.type, source: issue.source, status: issue.status, reason: issue.reason})
        }
    }
    for (const tag of history) {
        rows.push({kind: 'REVIEW', title: '旧 qB 完成标记', hash: tag.hash, source: '旧标签',
            status: 'REVIEW', reason: '无法凭标签判断上传结果，请核对订阅和文件。'})
    }
    return rows
}
