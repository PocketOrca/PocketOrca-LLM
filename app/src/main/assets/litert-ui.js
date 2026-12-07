// The standard APK keeps its GGUF picker and original engine controls.
(function () {
    if (!bridge("hasLiteRt")) return;

    const segment = document.getElementById("engineSeg");
    const picker = document.querySelector("#btnPick span");
    const pickerKey = "浏览选择 GGUF 或 LiteRT-LM";
    const hintKey = "请选择 .litertlm 文件，使用 CPU 或 GPU 在本机运行文本模型。";
    const translations = {
        en: ["Choose GGUF or LiteRT-LM", "Run a .litertlm text model locally on CPU or GPU."],
        "zh-TW": ["瀏覽選擇 GGUF 或 LiteRT-LM", "請選擇 .litertlm 檔案，使用 CPU 或 GPU 在本機執行文字模型。"],
        es: ["Elegir GGUF o LiteRT-LM", "Ejecuta un modelo de texto .litertlm en la CPU o GPU del dispositivo."]
    };
    for (const [lang, labels] of Object.entries(translations)) {
        if (I18N[lang]) Object.assign(I18N[lang], { [pickerKey]: labels[0], [hintKey]: labels[1] });
    }
    picker.dataset.i18n = pickerKey;
    picker.textContent = T(pickerKey);

    const hint = document.createElement("div");
    hint.className = "phint";
    hint.dataset.i18n = hintKey;
    hint.textContent = T(hintKey);
    segment.after(hint);

    for (const [id, label] of [["litert", "LiteRT GPU"], ["litert-cpu", "LiteRT CPU"]]) {
        if (segment.querySelector('[data-profile="' + id + '"]')) continue;
        const button = document.createElement("button");
        button.dataset.profile = id;
        button.textContent = label;
        segment.append(button);
    }

    const isLite = id => id === "litert" || id === "litert-cpu";
    const originalSetProfile = setProfile;
    function configure(file) {
        const lite = /\.litertlm$/i.test(file?.path || "");
        const previous = isLite(profileId) ? "lite" : "gguf";
        localStorage.setItem("lastEngine." + previous, profileId);
        const valid = Array.from(segment.querySelectorAll("button")).filter(button => {
            const matches = isLite(button.dataset.profile) === lite;
            button.style.display = matches ? "" : "none";
            return matches;
        });
        let selected = profileId;
        if (!valid.some(button => button.dataset.profile === selected)) {
            const saved = localStorage.getItem("lastEngine." + (lite ? "lite" : "gguf"));
            selected = valid.some(button => button.dataset.profile === saved) ? saved : (lite ? "litert" : "htp");
        }
        hint.hidden = !lite;
        originalSetProfile(selected);
        syncParameters();
    }

    function syncParameters() {
        const params = document.getElementById("params");
        params.classList.toggle("litert-params", isLite(profileId));
        params.classList.toggle("litert-gpu", profileId === "litert");
    }
    segment.addEventListener("click", syncParameters);
    const picked = window.onModelPicked;
    window.onModelPicked = function (file) {
        if (!file?.path) return picked(file);
        picked(file);
        configure(file);
    };
    configure(model);
})();
