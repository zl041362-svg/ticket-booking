INSERT INTO attractions (code, name, region, description, notice, refund_rule, opening_hours)
SELECT 'SUNSHINE', '阳光学院', '福建福州',
       '阳光学院于2001年依托国家“211工程”重点建设大学——福州大学创办。2015年经教育部批准，转设为民办本科高校，2017年被福建省教育厅列为硕士学位授予培育单位，2022年入选福建省一流应用型建设高校培育单位，2025年获批福建省硕士学位授予单位培育项目。学校综合实力位居前列：2026软科福建省民办本科排名（主榜）福建第一，全国第25；2026全国民办本科院校综合竞争力（综合类）福建第一，全国第12。',
       '小白车一元', '未使用可退', '8:00-20:00'
WHERE NOT EXISTS (SELECT 1 FROM attractions);
