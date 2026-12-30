export let aniData = {
    "id": "",
    "mikanTitle": "",
    "url": "",
    "standbyRssList": [],
    "title": "",
    "offset": 0,
    "offsetScope": "BOTH",
    "releaseDate": "2026-01-01",
    "week": 2,
    "season": 1,
    "cover": "",
    "image": "",
    "subgroup": "LoliHouse",
    "match": [],
    "exclude": [
        "720[Pp]",
        "\\d-\\d",
        "合集",
        "特别篇"
    ],
    "globalExclude": true,
    "ova": false,
    "pinyin": "",
    "enable": true,
    "currentEpisodeNumber": 0,
    "totalEpisodeNumber": 0,
    "totalEpisodeNumberLocked": false,
    "themoviedbName": "",
    "type": "mikan",
    "bgmUrl": "",
    "customDownloadPath": false,
    "downloadPath": "",
    "score": 0,
    "customEpisode": false,
    "customEpisodeStr": "",
    "customEpisodeGroupIndex": 0,
    "omit": true,
    "downloadNew": true,
    "notDownload": [],
    "episodeBans": [],
    "torrentBans": [],
    "ruleRevision": 0,
    "tmdb": {
        "id": "0",
        "name": "",
        "date": "2025-01-01 00:00:00"
    },
    "upload": true,
    "procrastinating": true,
    "customRenameTemplateEnable": false,
    "customRenameTemplate": "[${subgroup}] ${title} S${seasonFormat}E${episodeFormat}",
    "lastDownloadTime": 0,
    "lastRssCheckTime": 0,
    "customRssScheduleEnable": false,
    "rssScheduleWeeks": [],
    "rssScheduleTime": "",
    "lastRssScheduleTriggerTime": 0,
    "autoDeleteLocalFilesEnable": true,
    "autoDeleteLocalFilesHours": 2,
    "rssDownloadRuleName": "",
    "message": true,
    "customUploadEnable": false,
    "customUploadPathTarget": "",
    "customTags": [],
    "customTagsEnable": false
}

// Only initialize new drafts. Explicit server defaults (including false) take precedence.
export function newSubscription(data) {
    const draft = {...data}
    draft.totalEpisodeNumberLocked ??= false
    draft.downloadNew ??= true
    draft.omit ??= true
    draft.message ??= true
    draft.upload ??= true
    draft.autoDeleteLocalFilesEnable ??= true
    draft.autoDeleteLocalFilesHours ??= 2
    if (!draft.customRssScheduleEnable || !validSchedule(draft)) {
        draft.customRssScheduleEnable = false
        draft.rssScheduleTime = ''
    }
    return draft
}

export function validSchedule({rssScheduleWeeks: days, rssScheduleTime: time}) {
    return !!days?.length && days.every(day => Number.isInteger(day) && day >= 1 && day <= 7)
        && /^([01]\d|2[0-3]):[0-5]\d$/.test(time)
}

export function overrides(ani) {
    return [['下载目录', ani.customDownloadPath], ['上传目录', ani.customUploadEnable],
        ['重命名', ani.customRenameTemplateEnable], ['标签', ani.customTagsEnable]]
        .filter(([, enabled]) => enabled).map(([label]) => label).join('、')
}

export function subscriptionData({progressSummary, progressLabel, progressIssues, lastDownloadFormat, ...data}) {
    return data
}
