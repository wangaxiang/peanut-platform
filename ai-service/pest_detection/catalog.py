LABELS = [
    ("leaf_spot", "叶斑病", "圆形褐斑，常有黄色晕圈", "中后期温暖多雨、叶片长时间湿润", "轮作，清理病残体，改善通风排水", "吡唑醚菌酯"),
    ("rust", "锈病", "叶背橙褐色粉状小疱", "中后期暖湿、多露", "选抗病品种，减少田间自生苗和病残体", "查验登记用于花生锈病的杀菌剂"),
    ("stem_rot", "茎腐病", "茎基褐黑腐烂，幼苗萎蔫", "苗期，种子带病或高温积水", "选健康种子，与禾本科轮作，及时排涝", "查验登记用于花生茎腐病的种子处理剂"),
    ("southern_blight", "白绢病", "茎基白色菌丝及褐色菌核", "结荚期，高温高湿、郁闭", "拔除病株，深翻和轮作，控制田间湿度", "噻呋酰胺"),
    ("aphid", "蚜虫", "嫩梢和叶背群集小虫，叶片卷曲有蜜露", "苗期至开花期，温暖少雨", "保护瓢虫等天敌，及时巡查嫩梢", "噻虫嗪"),
    ("spider_mite", "红蜘蛛", "叶片失绿细点，重时叶背结网", "夏季炎热干燥", "观察叶背，减少扬尘，保护捕食螨", "螺螨酯"),
    ("grub", "蛴螬", "土中乳白色弯曲幼虫，荚果或根系被咬", "结荚至成熟期，成虫产卵地块", "腐熟肥料，轮作，耕翻捕虫", "查验登记用于花生蛴螬的地下害虫制剂"),
    ("bollworm", "棉铃虫", "嫩叶和花蕾有咬孔，可见条纹幼虫和虫粪", "花针至结荚期，夏季虫峰", "性诱监测，保护天敌，重点检查低龄幼虫", "氯虫苯甲酰胺"),
]
LABEL_MAP = {
    i: dict(id=i, key=key, name=name, type="disease" if i < 4 else "insect",
            symptoms=symptoms, riskConditions=risk, culturalControl=control, pesticideReference=pesticide,
            safety="仅使用对花生及该防治对象有有效登记的产品，遵守标签剂量、安全间隔期和防护要求。")
    for i, (key, name, symptoms, risk, control, pesticide) in enumerate(LABELS)
}
SAMPLES = {label["key"]: label for label in LABEL_MAP.values()}
