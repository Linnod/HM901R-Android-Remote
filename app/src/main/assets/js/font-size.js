import { $ } from "./ui.js";

function bindSize(input, label, onChange) {
  const smaller = input.previousElementSibling, larger = input.nextElementSibling;
  const min = +input.min, max = +input.max;
  function apply(value) {
    input.value = value;
    const percent = input.valueAsNumber;
    input.style.setProperty("--fill", (percent - min) * 100 / (max - min) + "%");
    input.setAttribute("aria-valuetext", percent + "%");
    label.value = percent + "%";
    smaller.disabled = percent === min;
    larger.disabled = percent === max;
  }
  input.oninput = () => { apply(input.value); onChange(input.valueAsNumber, true); };
  smaller.onclick = () => { input.stepDown(); apply(input.value); onChange(input.valueAsNumber, false); };
  larger.onclick = () => { input.stepUp(); apply(input.value); onChange(input.valueAsNumber, false); };
  return apply;
}

export function setupFontSizes() {
  const panel = $("fontSettings");
  const controls = panel.querySelectorAll('input[type="range"]');
  for (const input of controls) {
    const key = "hm901rFont_" + input.name;
    const label = panel.querySelector('output[for="' + input.id + '"]');
    const min = +input.min, max = +input.max;
    const saved = Number(localStorage.getItem(key));
    if (saved >= min && saved <= max && (saved - min) % input.step === 0) input.value = saved;

    function update(percent) {
      document.documentElement.style.setProperty("--" + input.name + "-scale", percent / 100);
    }
    const apply = bindSize(input, label, percent => {
      update(percent);
      localStorage.setItem(key, input.value);
    });
    apply(input.value);
    update(input.valueAsNumber);
  }
  $("resetFontSizes").onclick = () => {
    for (const input of controls) {
      input.value = input.defaultValue;
      input.dispatchEvent(new Event("input"));
    }
  };
}
