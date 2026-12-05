import 'dart:async';
import 'dart:convert';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

const ctl = MethodChannel('live_dub/ctl');
const evc = EventChannel('live_dub/ev');

const dialects = {
  'fusha': 'الفصحى',
  'iraqi': 'العراقية',
  'egyptian': 'المصرية',
  'gulf': 'الخليجية',
  'levantine': 'الشامية',
  'moroccan': 'المغربية',
};

final Map<String, dynamic> cfg = {
  'keys': '',
  'model': 'gemini-3.5-flash',
  'fallback': 'gemini-3.5-flash-lite',
  'dialect': 'fusha',
  'gain': 12.0,
  'chunk': 8.0,
  'overlay': false,
  'font': 18.0,
  'showOrig': true,
  'extra': '',
};

Future<void> saveCfg() async {
  try {
    await ctl.invokeMethod('savePrefs', jsonEncode(cfg));
  } catch (_) {}
}

List<String> keyList() => (cfg['keys'] as String)
    .split(RegExp(r'[\s,]+'))
    .where((e) => e.isNotEmpty)
    .toList();

void main() => runApp(const App());

class App extends StatelessWidget {
  const App({super.key});

  @override
  Widget build(BuildContext context) => MaterialApp(
        debugShowCheckedModeBanner: false,
        title: 'مترجم Gemini',
        theme: ThemeData(
            useMaterial3: true,
            brightness: Brightness.dark,
            colorSchemeSeed: Colors.indigo),
        builder: (c, w) =>
            Directionality(textDirection: TextDirection.rtl, child: w!),
        home: const Home(),
      );
}

class Item {
  final String lang;
  final String src;
  final String tr;
  Item(this.lang, this.src, this.tr);
}

class Home extends StatefulWidget {
  const Home({super.key});
  @override
  State<Home> createState() => _HomeState();
}

class _HomeState extends State<Home> with WidgetsBindingObserver {
  bool running = false;
  bool busy = false;
  bool isErr = false;
  String status = 'جاهز. أدخل مفتاح Gemini من الإعدادات ثم ابدأ.';
  final List<Item> items = [];
  StreamSubscription? sub;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    sub = evc.receiveBroadcastStream().listen(_on, onError: (_) {});
    ctl.invokeMethod<String>('loadPrefs').then((s) {
      if (s != null && s.isNotEmpty) {
        try {
          cfg.addAll(Map<String, dynamic>.from(jsonDecode(s) as Map));
        } catch (_) {}
      }
      if (mounted) setState(() {});
    });
    ctl.invokeMethod<bool>('isRunning').then((v) {
      if (mounted && v == true) setState(() => running = true);
    });
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    sub?.cancel();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState s) async {
    if (s == AppLifecycleState.resumed && cfg['overlay'] == true) {
      final ok = await ctl.invokeMethod<bool>('hasOverlay') ?? false;
      if (!ok && mounted) {
        setState(() => cfg['overlay'] = false);
        saveCfg();
      }
    }
  }

  void _on(dynamic e) {
    final m = Map<String, dynamic>.from(e as Map);
    setState(() {
      switch (m['t']) {
        case 'status':
          status = m['v'] as String;
          isErr = false;
          break;
        case 'warn':
          status = m['v'] as String;
          isErr = true;
          break;
        case 'item':
          items.add(Item(m['lang'] as String, m['src'] as String, m['tr'] as String));
          if (items.length > 200) items.removeAt(0);
          isErr = false;
          status = 'يستمع ويترجم…';
          break;
        case 'state':
          running = m['running'] as bool;
          busy = false;
          if (running) {
            status = 'يستمع ويترجم…';
            isErr = false;
          } else if (!isErr) {
            status = 'متوقف';
          }
          break;
        case 'error':
          busy = false;
          isErr = true;
          status = m['v'] as String;
          break;
      }
    });
  }

  Future<void> _toggleOverlay(bool v) async {
    if (v) {
      final ok = await ctl.invokeMethod<bool>('hasOverlay') ?? false;
      if (!ok) await ctl.invokeMethod('requestOverlay');
    }
    if (mounted) setState(() => cfg['overlay'] = v);
    saveCfg();
  }

  Future<void> _openSettings() async {
    await Navigator.push(
        context, MaterialPageRoute(builder: (_) => const SettingsPage()));
    if (mounted) setState(() {});
  }

  Future<void> _toggle() async {
    if (running) {
      await ctl.invokeMethod('stop');
      return;
    }
    if (keyList().isEmpty) {
      setState(() {
        isErr = true;
        status = 'أدخل مفتاح Gemini API من الإعدادات أولًا';
      });
      await _openSettings();
      return;
    }
    setState(() {
      busy = true;
      isErr = false;
      status = 'جارٍ البدء…';
      items.clear();
    });
    try {
      await saveCfg();
      await ctl.invokeMethod('start', jsonEncode(cfg));
    } on PlatformException catch (e) {
      if (mounted) {
        setState(() {
          busy = false;
          isErr = true;
          status = e.message ?? 'حدث خطأ';
        });
      }
    }
  }

  Widget _card(Item it) {
    return Card(
      margin: const EdgeInsets.symmetric(vertical: 4),
      child: Padding(
        padding: const EdgeInsets.all(12),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            if (it.lang.isNotEmpty)
              Text(it.lang,
                  style: const TextStyle(
                      fontSize: 11, color: Colors.lightBlueAccent)),
            Text(it.tr.isEmpty ? '…' : it.tr,
                style:
                    const TextStyle(fontSize: 18, fontWeight: FontWeight.w600)),
            const SizedBox(height: 6),
            Directionality(
              textDirection: TextDirection.ltr,
              child: Text(it.src,
                  style: const TextStyle(fontSize: 13, color: Colors.white60)),
            ),
          ],
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: const Text('مترجم Gemini المباشر'),
        actions: [
          IconButton(
              icon: const Icon(Icons.settings),
              onPressed: busy || running ? null : _openSettings)
        ],
      ),
      body: SafeArea(
        child: Padding(
          padding: const EdgeInsets.all(12),
          child: Column(
            children: [
              DropdownButtonFormField<String>(
                value: cfg['dialect'] as String,
                isExpanded: true,
                decoration: const InputDecoration(
                    labelText: 'الترجمة إلى (اللهجة)',
                    border: OutlineInputBorder()),
                items: dialects.entries
                    .map((e) =>
                        DropdownMenuItem(value: e.key, child: Text(e.value)))
                    .toList(),
                onChanged: (busy || running)
                    ? null
                    : (v) {
                        setState(() => cfg['dialect'] = v!);
                        saveCfg();
                      },
              ),
              SwitchListTile(
                contentPadding: EdgeInsets.zero,
                title: const Text('نافذة عائمة فوق التطبيقات'),
                subtitle: const Text('تُطبَّق عند بدء الالتقاط'),
                value: cfg['overlay'] == true,
                onChanged: (busy || running) ? null : _toggleOverlay,
              ),
              Padding(
                padding: const EdgeInsets.symmetric(vertical: 8),
                child: Text(status,
                    textAlign: TextAlign.center,
                    style: TextStyle(
                        color: isErr ? Colors.redAccent : Colors.white70)),
              ),
              SizedBox(
                width: double.infinity,
                height: 52,
                child: FilledButton.icon(
                  onPressed: busy ? null : _toggle,
                  icon: Icon(running ? Icons.stop : Icons.play_arrow),
                  label: Text(running ? 'إيقاف' : 'ابدأ الالتقاط والترجمة'),
                ),
              ),
              const SizedBox(height: 8),
              Expanded(
                child: items.isEmpty
                    ? const Center(
                        child: Text('ستظهر الترجمة والنص الأصلي هنا',
                            style: TextStyle(color: Colors.white54)))
                    : ListView.builder(
                        reverse: true,
                        itemCount: items.length,
                        itemBuilder: (c, i) => _card(items[items.length - 1 - i]),
                      ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

class SettingsPage extends StatefulWidget {
  const SettingsPage({super.key});
  @override
  State<SettingsPage> createState() => _SettingsState();
}

class _SettingsState extends State<SettingsPage> {
  late final keys = TextEditingController(text: cfg['keys'] as String);
  late final model = TextEditingController(text: cfg['model'] as String);
  late final fb = TextEditingController(text: cfg['fallback'] as String);
  late final extra = TextEditingController(text: cfg['extra'] as String);

  @override
  void dispose() {
    keys.dispose();
    model.dispose();
    fb.dispose();
    extra.dispose();
    super.dispose();
  }

  void _snack(String s) =>
      ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(s)));

  Future<void> _pick(TextEditingController c, String k) async {
    final ks = keyList();
    if (ks.isEmpty) {
      _snack('أدخل مفتاح Gemini أولًا');
      return;
    }
    try {
      final l = await ctl.invokeMethod<List<dynamic>>('listModels', ks.first);
      final names = (l ?? []).cast<String>();
      if (!mounted) return;
      final p = await showModalBottomSheet<String>(
        context: context,
        builder: (ctx) => ListView(children: [
          for (final n in names)
            ListTile(
                title: Text(n, textDirection: TextDirection.ltr),
                onTap: () => Navigator.pop(ctx, n)),
        ]),
      );
      if (p != null) {
        c.text = p;
        cfg[k] = p;
        saveCfg();
      }
    } on PlatformException catch (e) {
      _snack(e.message ?? 'تعذّر جلب القائمة');
    }
  }

  Widget _slider(String t, String k, double mn, double mx, int dv, String suf) {
    final v = (cfg[k] as num).toDouble().clamp(mn, mx).toDouble();
    return Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
      Text('$t: ${v.round()}$suf'),
      Slider(
          value: v,
          min: mn,
          max: mx,
          divisions: dv,
          onChanged: (x) {
            setState(() => cfg[k] = x);
            saveCfg();
          }),
    ]);
  }

  Widget _field(TextEditingController c, String k, String label,
      {int lines = 1, bool pick = false}) {
    return Padding(
      padding: const EdgeInsets.only(bottom: 12),
      child: TextField(
        controller: c,
        minLines: lines,
        maxLines: lines == 1 ? 1 : 5,
        textDirection: TextDirection.ltr,
        decoration: InputDecoration(
          labelText: label,
          border: const OutlineInputBorder(),
          suffixIcon: pick
              ? IconButton(
                  icon: const Icon(Icons.list), onPressed: () => _pick(c, k))
              : null,
        ),
        onChanged: (v) {
          cfg[k] = v;
          saveCfg();
        },
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('الإعدادات')),
      body: ListView(
        padding: const EdgeInsets.all(14),
        children: [
          _field(keys, 'keys', 'مفاتيح Gemini API (كل مفتاح في سطر)', lines: 2),
          _field(model, 'model', 'النموذج الأساسي', pick: true),
          _field(fb, 'fallback', 'النموذج الاحتياطي (عند تجاوز الحد)', pick: true),
          const Divider(),
          _slider('حساسية الصوت (أقصى تضخيم)', 'gain', 1, 20, 19, 'x'),
          _slider('طول الدفعة (أقصر = أسرع، أطول = أدق)', 'chunk', 3, 15, 12, ' ث'),
          const Divider(),
          _slider('حجم خط النافذة العائمة', 'font', 12, 32, 20, ''),
          SwitchListTile(
            contentPadding: EdgeInsets.zero,
            title: const Text('إظهار النص الأصلي في النافذة'),
            value: cfg['showOrig'] == true,
            onChanged: (v) {
              setState(() => cfg['showOrig'] = v);
              saveCfg();
            },
          ),
          const Divider(),
          _field(extra, 'extra', 'تعليمات إضافية للترجمة (اختياري)', lines: 2),
        ],
      ),
    );
  }
}
