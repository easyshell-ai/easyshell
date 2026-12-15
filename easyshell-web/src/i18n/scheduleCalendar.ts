import type { SupportedLanguage } from './localeResources';

const labels: Record<SupportedLanguage, [string, string, string, string]> = {
  'zh-CN': ['夏令时回拨', '仅执行第一次', '两个时刻都执行', '春季跳时中不存在的本地时间将跳过。'],
  'zh-TW': ['夏令時間回撥', '只執行第一次', '兩個時刻都執行', '春季跳時中不存在的當地時間將略過。'],
  'en-US': ['Repeated local times', 'Run only the first time', 'Run at both times', 'Local times skipped by a forward clock change are omitted.'],
  'ja-JP': ['夏時間終了時の重複', '最初の時刻のみ実行', '両方の時刻に実行', '時計が進み存在しない現地時刻はスキップします。'],
  'ko-KR': ['일광 절약 시간 종료', '첫 번째 시각에만 실행', '두 시각 모두 실행', '시계가 앞당겨져 존재하지 않는 현지 시각은 건너뜁니다.'],
  'fr-FR': ['Heure répétée', 'Première occurrence uniquement', 'Les deux occurrences', 'Les heures inexistantes lors du passage à l’heure d’été sont ignorées.'],
  'de-DE': ['Doppelte Ortszeit', 'Nur beim ersten Mal', 'Beide Male', 'Beim Vorstellen der Uhr entfallene Zeiten werden ausgelassen.'],
  'es-ES': ['Hora repetida', 'Solo la primera vez', 'Ambas veces', 'Se omiten las horas que no existen al adelantar el reloj.'],
  'pt-BR': ['Hora local repetida', 'Apenas na primeira vez', 'Nas duas vezes', 'Horários inexistentes ao adiantar o relógio são ignorados.'],
  'ru-RU': ['Повтор местного времени', 'Только в первый раз', 'Оба раза', 'Несуществующее при переводе часов вперёд время пропускается.'],
};

export function calendarLabels(language: SupportedLanguage) {
  const [overlap, first, both, gap] = labels[language];
  return { overlap, first, both, gap };
}
