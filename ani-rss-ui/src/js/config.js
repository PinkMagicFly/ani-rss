export let configData = {
    "mikanHost": "https://mikanime.tv",
    "tmdbApi": "https://api.themoviedb.org",
    "tmdbApiKey": "",
    "tmdbAnime": true,
    "downloadToolType": "qBittorrent",
    "downloadRetry": 3,
    "downloadToolHost": "",
    "downloadToolUsername": "",
    "downloadToolPassword": "",
    "qbUseDownloadPath": false,
    "ratioLimit": -2,
    "seedingTimeLimit": -2,
    "inactiveSeedingTimeLimit": -2,
    "downloadPathTemplate": "/downloads/${title}/Season ${season}",
    "ovaDownloadPathTemplate": "/downloads/OVA/${title}",
    "customTags": [],
    "delayedDownload": 0,
    "scoreShow": true,
    "rssSleepMinutes": 30,
    "renameSleepSeconds": 10,
    "rename": true,
    "rss": true,
    "rssTimeout": 20,
    "rssDownloadRuleTemplates": [],
    "fileExist": false,
    "awaitStalledUP": true,
    "delete": false,
    "deleteStandbyRSSOnly": false,
    "offset": false,
    "titleYear": false,
    "autoDisabled": false,
    "skip5": true,
    "standbyRss": false,
    "coexist": false,
    "logsMax": 2048,
    "debug": false,
    "proxy": false,
    "proxyList": "",
    "proxyHost": "",
    "proxyPort": 8080,
    "proxyUsername": "",
    "proxyPassword": "",
    "downloadCount": 0,
    "login": {
        "username": "admin",
        "password": ""
    },
    "multiLoginForbidden": true,
    "loginEffectiveHours": 3,
    "exclude": [
        "720[Pp]",
        "\\d-\\d",
        "合集",
        "特别篇"
    ],
    "importExclude": false,
    "enabledExclude": false,
    "bgmJpName": false,
    "tmdb": false,
    "tmdbId": false,
    "tmdbLanguage": "zh-CN",
    "tmdbRomaji": false,
    "ipWhitelist": false,
    "ipWhitelistStr": "",
    "showPlaylist": true,
    "omit": true,
    "apiKey": "",
    "weekShow": true,
    "downloadNew": false,
    "innerIP": false,
    "renameTemplate": "[${subgroup}] ${title} S${seasonFormat}E${episodeFormat}",
    "renameDelYear": false,
    "renameDelTmdbId": false,
    "maxFileNameLength": 0,
    "verifyLoginIp": false,
    "autoTrackersUpdate": false,
    "trackersUpdateUrls": "https://cf.trackerslist.com/best.txt",
    "notificationTemplate": "",
    "version": "",
    "bgmImage": "large",
    "customEpisode": false,
    "customEpisodeStr": "",
    "customEpisodeGroupIndex": 0,
    "upload": true,
    "upLimit": 0,
    "dlLimit": 0,
    "procrastinating": false,
    "procrastinatingDay": 14,
    "updateTotalEpisodeNumber": false,
    "forceUpdateTotalEpisodeNumber": false,
    "configBackup": false,
    "configBackupDay": 7,
    "showLastDownloadTime": false,
    "uploadSettings": [],
    "messageSettings": [],
    "procrastinatingMasterOnly": true,
    "limitLoginAttempts": true,
    "buildInfo": '',
    "reverseProxyTrustIpList": [],
    "reverseProxyTrustIpListEnabled": false,
    "subtitleIndependentFolderEnabled": false,
    "subtitleIndependentFolderName": "Subs"
}

export const events = {
    DOWNLOAD_START: '开始下载', DOWNLOAD_END: '下载完成', ERROR: '错误',
    OMIT: '缺集', PROCRASTINATING: '摸鱼检测', COMPLETED: '订阅完结'
}

export function missingFields(row, upload) {
    const fields = upload ? {
        openListUploadHost: '本机地址', openListUploadApiKey: 'API Key', openListUploadPath: '上传目录',
        openListUploadLocalPathPrefix: '下载路径前缀', openListUploadLocalOpenListPathPrefix: '挂载路径前缀'
    } : row.serverChanType === 'SERVER_CHAN' ? {serverChanSendKey: 'SendKey'}
        : row.serverChanType === 'SERVER_CHAN_3' ? {serverChan3ApiUrl: 'API URL'} : {serverChanType: '版本'}
    const missing = Object.entries(fields).filter(([key]) => !row[key]?.trim()).map(([, label]) => label)
    if (!upload && !row.statusList?.length) missing.push('消息事件')
    return missing.length ? '缺少' + missing.join('、') : ''
}

export function channelHint(config, upload, ani) {
    const rows = config?.[upload ? 'uploadSettings' : 'messageSettings']
    const selected = rows?.find(row => row.enable)
    if (!selected) return rows?.length ? '全局渠道未启用' : '全局渠道未配置'
    const missing = missingFields(selected, upload)
    if (missing) return missing
    if (!upload) return selected.statusList.map(key => events[key]).join('、')
    if (ani?.ova && !ani.customUploadEnable && !selected.openListUploadOvaPath) return '缺少剧场版上传目录'
    if (!selected.openListUploadNoOverwriteConfirmed) return '未确认防覆盖，仅登记文件'
    return ani?.customUploadEnable ? '使用本订阅上传目录' : '使用全局上传目录'
}
