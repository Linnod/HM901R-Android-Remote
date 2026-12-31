// Run before the stylesheet and body so the first frame uses the saved accent.
document.documentElement.dataset.theme =
  localStorage.getItem("hm901rTheme") || "mint";
