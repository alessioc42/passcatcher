import { api } from './api.js';

export const t = (key, ...substitutions) => api.i18n.getMessage(key, substitutions.map(String)) || key;

/** Fills every `data-i18n` element, and names icon buttons with `data-i18n-label`. The language tag is that of the messages actually shown. */
export function localize(root = document) {
  document.documentElement.lang = t('languageTag');
  for (const element of root.querySelectorAll('[data-i18n]')) element.textContent = t(element.dataset.i18n);
  for (const element of root.querySelectorAll('[data-i18n-label]')) {
    element.ariaLabel = element.title = t(element.dataset.i18nLabel);
  }
}
