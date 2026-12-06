UPDATE attractions
SET region = '福建省福州市',
    description = '以登山步道和观景平台为主的演示景区。游客按选定场次入园。',
    notice = '请在所选场次内到达入口，出示电子票核验。',
    refund_rule = '场次开始前且整单未核销，可申请整单退票。具体条件以所选票种为准。'
WHERE code = 'QINGLAN'
  AND region = '' AND description = '' AND notice = '' AND refund_rule = '';
