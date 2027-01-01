package cn.tingmo.app

internal const val AMBIENCE_INDEX = "ambience.tsv"
internal const val LEGACY_AMBIENCE_DIGEST = "4d094b8d2df6b82b6e5f64161ff6f30d9db712b13c92ac16dc56230c8b849d5d"
internal const val PRE_REVIEW_AMBIENCE_DIGEST = "9c18990d0fc4f71e53b8832956aa4f7bc0c7b2bce559be3a06fd759a8b928a4f"
internal const val AMBIENCE_DIGEST = "894470e4f462dd5123f0dd2a6dc50fed9568d4918ad9646caf425a9e2ac81999"

internal val ambienceTags = mapOf(
    "rain" to listOf("雨夜", "大雨", "雨幕", "细雨"),
    "window_rain" to listOf("窗外雨声", "雨打窗", "雨落屋檐"),
    "sea" to listOf("海浪", "拍岸", "潮水"),
    "wind" to listOf("风声", "狂风", "风吹过"),
    "forest" to listOf("林间", "树林", "森林"),
    "night" to listOf("夜虫", "虫鸣", "虫声"),
    "env_thunder" to listOf("远处雷声隆隆", "远雷滚滚", "天边隐隐传来雷声"),
    "env_falls" to listOf("瀑布轰鸣", "瀑布飞流直下", "瀑布的轰鸣声"),
    "env_frogs" to listOf("蛙声一片", "蛙鸣阵阵", "蛙声此起彼伏"),
    "env_leaves" to listOf("树叶沙沙作响", "树叶沙沙地响", "风吹树叶沙沙响"),
    "env_hearth" to listOf("壁炉里噼啪作响", "壁炉里的火苗", "壁炉里燃着火"),
    "env_clock" to listOf("摆钟滴答作响", "摆钟的滴答声", "摆钟滴答滴答"),
    "env_rail" to listOf("火车哐当哐当", "火车咣当咣当", "火车有节奏地摇晃"),
    "env_fountain" to listOf("喷泉哗哗作响", "喷泉的水声", "喷泉哗啦啦"),
)

internal val soundHashes =
    mapOf(
        "calm" to "70379be6bbe6c6982d5d70fb4f1dfcca3d8b007504b7688e9cdefb5a11f38cd6",
        "forest" to "ab602f20f30c182b0ec964660aaa80b1f8e35284b19938ba4cf3169851b9dbe8",
        "night" to "d96c3a62de432b213e0adcaa74a17791976b1ae7767ae3bd9b2c49f40ff394b6",
        "rain" to "91ed49d982affe84d2fd6dd57e8320796ce365e72e584bca997ef49c43fa1604",
        "sea" to "207ac1e74db3bb1c34d42cf7297ff9d96e7de328c5fa64aaf186b242375b2a91",
        "tender" to "4e02b0162936a0b19ef564d611d1639616fc87d40476f2310ff1dba5931d2666",
        "tense" to "609d2110d60f24ac4c1910dc59d05ffd2efdd26b327cab893c929908e7a1e802",
        "wind" to "ba257becff1e62f037a1c30683a5fc99272bb0dad534471c7a5b4e1ac2a0ae4f",
        "window_rain" to "2eec1ec5bb8160dc56a3824bd8d3a57ba11f016cde6da7f8e5df076a7fdd89f0",
    )
