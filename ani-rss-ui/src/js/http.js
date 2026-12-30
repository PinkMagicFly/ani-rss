import api from "@/js/api.js";
import CryptoJS from "crypto-js";
import {authorization} from "./global.js";

/**
 * 获取设置
 * @returns {Promise<unknown>}
 */
export let config = () => api.post('api/config')
export const displayConfig = () => api.post('api/config?display=true')

/**
 * 修改设置
 * @param config 设置
 * @returns {Promise<unknown>}
 */
export let setConfig = (config) => api.post('api/setConfig', config);

/**
 * 订阅列表
 * @returns {Promise<unknown>}
 */
export let listAni = () => api.post('api/listAni')

/**
 * 添加订阅
 * @param ani 订阅
 * @returns {Promise<unknown>}
 */
export let addAni = (ani) => api.post('api/addAni', ani)

/**
 * 修改订阅
 * @param move 自动移动本地文件
 * @param ani 订阅
 * @returns {Promise<unknown>}
 */
export let setAni = (move, ani) => api.post(`api/setAni?move=${move}`, ani)

export const downloadRules = request => api.post('api/downloadRules', request)

export const previewDeletion = ids => api.post('api/previewDeletion', ids)
export const pendingDeletion = () => api.post('api/pendingDeletion')
export const deleteAni = (ids, token, resume) => api.post(
    'api/deleteAni?deleteFiles=true&resume=' + Boolean(resume), ids, {'X-Confirm-Deletion': token})

/**
 * 关于
 * @returns {Promise<unknown>}
 */
export let about = () => api.post('api/about')

/**
 * 获取Mikan番剧列表
 * @param text 关键词
 * @param season 季度
 * @returns {Promise<unknown>}
 */
export let mikan = (text, season) => api.post(`api/mikan?text=${encodeURIComponent(text)}`, season)

/**
 * 获取Mikan番剧的字幕组列表
 * @param url 番剧url
 * @returns {Promise<unknown>}
 */
export let mikanGroup = (url) => api.post(`api/mikanGroup?url=${encodeURIComponent(url)}`)

/**
 * 刷新全部订阅
 * @returns {Promise<unknown>}
 */
export let refreshAll = () => api.post('api/refreshAll')

/**
 * 刷新订阅
 * @param ani 订阅
 * @returns {Promise<unknown>}
 */
export let refreshAni = (ani) => api.post('api/refreshAni', ani)

/**
 * 将RSS转换为订阅
 * @param ani 订阅
 * @returns {Promise<unknown>}
 */
export let rssToAni = (ani) => api.post('api/rssToAni', ani)

/**
 * 预览订阅
 * @param ani 订阅
 * @returns {Promise<unknown>}
 */
export let previewAni = (ani, sourceId) => {
    const query = sourceId ? '?sourceId=' + encodeURIComponent(sourceId) : ''
    return api.post('api/previewAni' + query, ani)
}

/**
 * 日志
 * @returns {Promise<unknown>}
 */
export let logs = task => api.post('api/logs' + (task ? '?taskId=' + encodeURIComponent(task) : ''))

/**
 * 清理日志
 * @returns {Promise<unknown>}
 */
export let clearLogs = () => api.post('api/clearLogs')

/**
 * 获取TMDB标题
 * @param ani 订阅
 * @returns {Promise<unknown>}
 */
export let getThemoviedbName = (ani) => api.post('api/getThemoviedbName', ani)

/**
 * 获取TMDB剧集组
 * @param ani 订阅
 * @returns {Promise<unknown>}
 */
export let getThemoviedbGroup = (ani) => api.post('api/getThemoviedbGroup', ani)

/**
 * 测试通知
 * @param notificationConfig 通知设置
 * @returns {Promise<unknown>}
 */
export let testNotification = (notificationConfig) => api.post('api/testNotification', notificationConfig)

/**
 * 新的通知
 * @returns {Promise<unknown>}
 */
export let newNotification = () => api.post('api/newNotification')

/**
 * 获取BGM标题
 * @param ani 订阅
 * @returns {Promise<unknown>}
 */
export let getBgmTitle = (ani) => api.post('api/getBgmTitle', ani)


/**
 * 搜索BGM条目
 * @param name 关键词
 * @returns {Promise<unknown>}
 */
export let searchBgm = (name) => api.post(`api/searchBgm?name=${encodeURIComponent(name)}`)

/**
 * 代理测试
 * @param url url
 * @param config 设置
 * @returns {Promise<unknown>}
 */
export let testProxy = (url, config) => api.post(`api/testProxy?url=${encodeURIComponent(url)}`, config)

/**
 * 下载列表
 * @returns {Promise<unknown>}
 */
export let torrentsInfos = () => api.post('api/torrentsInfos')

/**
 * 更新总集数
 * @param force 强制
 * @param ids ids
 * @returns {Promise<unknown>}
 */
export let updateTotalEpisodeNumber = (force, ids) => api.post(`api/updateTotalEpisodeNumber?force=${force}`, ids)

/**
 * 批量 启用/禁用 订阅
 * @param value true/false
 * @param ids ids
 * @returns {Promise<unknown>}
 */
export let batchEnable = (value, ids) => api.post(`api/batchEnable?value=${value}`, ids)

/**
 * 导入订阅
 * @param anis 订阅列表
 * @returns {Promise<unknown>}
 */
export let importAni = (anis) => api.post('api/importAni', anis)

/**
 * 停止服务
 * @param status 0:重启 2:关闭
 * @returns {Promise<unknown>}
 */
export let stop = (status) => api.post(`api/stop?status=${status}`)

/**
 * 刷新封面
 * @param ani 订阅
 * @returns {Promise<unknown>}
 */
export let refreshCover = (ani) => api.post('api/refreshCover', ani)

/**
 * 获取下载位置
 * @param ani 订阅
 * @returns {Promise<unknown>}
 */
export let downloadPath = (ani) => api.post('api/downloadPath', ani)

/**
 * 更新trackers
 * @param config 设置
 * @returns {Promise<unknown>}
 */
export let trackersUpdate = (config) => api.post('api/trackersUpdate', config)

/**
 * 清理缓存
 * @returns {Promise<unknown>}
 */
export let clearCache = () => api.post('api/clearCache')

/**
 * 下载器测试
 * @param config 设置
 * @returns {Promise<unknown>}
 */
export let downloadLoginTest = (config) => api.post('api/downloadLoginTest', config)

/**
 * 登录
 * @param user
 * @returns {Promise<unknown>}
 */
export let login = (user) => {
    user = JSON.parse(JSON.stringify(user))
    user.password = CryptoJS['MD5'](user.password).toString()
    return api.post('api/login', user)
}

/**
 * 测试IP白名单
 * @returns {Promise<Response>}
 */
export let testIpWhitelist = () => fetch('api/testIpWhitelist', {method: 'post'}).then(res => res.json())

/**
 * 获取视频列表
 * @param ani 订阅
 * @returns {Promise<unknown>}
 */
export let playList = (ani) => api.post('api/playList', {url: ani.url})
export const releasePlayback = () => api.post('api/playList?release=true', {})

/**
 * 获取内封字幕
 * @param file 视频文件路径
 * @returns {Promise<unknown>}
 */
export let getSubtitles = (file) => api.post('api/getSubtitles', {file})

/**
 * 开始下载合集
 * @param info 合集
 * @returns {Promise<unknown>}
 */
export let startCollection = (info) => api.post('api/startCollection', info)

/**
 * 预览合集
 * @param info 合集
 * @returns {Promise<unknown>}
 */
export let previewCollection = (info) => api.post('api/previewCollection', info)

/**
 * 获取合集字幕组
 * @param info 合集
 * @returns {Promise<unknown>}
 */
export let getCollectionSubgroup = (info) => api.post('api/getCollectionSubgroup', info)

/**
 * 将指定id的BGM番剧转换为订阅
 * @param id BGM的ID
 * @returns {Promise<unknown>}
 */
export let getAniBySubjectId = (id) => api.post(`api/getAniBySubjectId?id=${id}`)

/**
 * 删除缓存的种子
 * @param id 订阅id
 * @param hash 种子hash
 * @returns {Promise<unknown>}
 */
export let deleteTorrent = (id, hash) => api.post(`api/deleteTorrent?id=${encodeURIComponent(id)}&hash=${encodeURIComponent(hash)}`)

export let importConfig = (file) => {
    const formData = new FormData();
    formData.append("file", file);
    return fetch('api/importConfig', {
        method: 'POST',
        body: formData,
        headers: {
            'Authorization': authorization.value
        }
    }).then(res => res.json())
}

export const deliveryTasks = () => api.post('api/deliveryTasks')
export const retryUpload = (hash, id, owner) => api.post(`api/retryUpload?hash=${encodeURIComponent(hash)}&id=${id}`, null, {'X-Subscription-Id': owner})
export const continueUpload = (hash, id, owner) => api.post(`api/continueUpload?hash=${encodeURIComponent(hash)}&id=${id}`, null, {'X-Subscription-Id': owner})
export const resendMessage = (hash, id, owner) => api.post(`api/resendMessage?id=${id}${hash ? "&hash=" + encodeURIComponent(hash) : ""}`, null, {'X-Subscription-Id': owner})

export const episodeProgress = request => api.post(
    request.action === 'PREVIEW' ? 'api/episodeProgress' : 'api/episodeAction', request)

export const recoveryMode = () => api.post('api/recoveryMode')
export const recoveryFiles = () => api.post('api/recoveryFiles')
export const recoveryHistory = () => api.post('api/recoveryHistory')
export const recoveryDecision = request => api.post('api/recoveryDecision', request)
