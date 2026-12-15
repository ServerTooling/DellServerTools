// Speak mode's speech engines on Windows: System.Speech (part of .NET Framework on every Windows 10/11), driven by
// the app over stdin/stdout with one line per message. Text travels base64 (UTF-8) so any language and any quote
// survives. Compiled by Windows PowerShell's Add-Type (C# 5): no string interpolation, no ?. operator.
using System;
using System.Collections.Generic;
using System.Globalization;
using System.Speech.Recognition;
using System.Speech.Synthesis;
using System.Text;

public static class DstSpeech
{
    static readonly object Gate = new object();
    static SpeechSynthesizer tts;
    static SpeechRecognitionEngine stt;
    static readonly Dictionary<Prompt, string> ids = new Dictionary<Prompt, string>();
    static bool listening;
    static string lastHeard = "";

    static void Send(string line)
    {
        lock (Gate) { Console.Out.WriteLine(line); Console.Out.Flush(); }
    }

    static string B(string s) { return Convert.ToBase64String(Encoding.UTF8.GetBytes(s ?? "")); }
    static string U(string b) { return Encoding.UTF8.GetString(Convert.FromBase64String(b)); }

    public static void Run()
    {
        tts = new SpeechSynthesizer();
        tts.SetOutputToDefaultAudioDevice();
        tts.SpeakCompleted += delegate (object s, SpeakCompletedEventArgs e)
        {
            string id = null;
            lock (Gate) { if (ids.TryGetValue(e.Prompt, out id)) ids.Remove(e.Prompt); }
            // A cancelled prompt was replaced or stopped: the app no longer waits for it.
            if (id != null && !e.Cancelled) Send("DONE " + id);
        };

        string sttProblem = null;
        try
        {
            try { stt = new SpeechRecognitionEngine(CultureInfo.CurrentUICulture); }
            catch (Exception) { stt = new SpeechRecognitionEngine(); }
            stt.LoadGrammar(new DictationGrammar());
            stt.SetInputToDefaultAudioDevice();
            stt.InitialSilenceTimeout = TimeSpan.FromSeconds(8);
            stt.EndSilenceTimeout = TimeSpan.FromMilliseconds(1200);
            stt.EndSilenceTimeoutAmbiguous = TimeSpan.FromMilliseconds(1500);
            stt.SpeechHypothesized += delegate (object s, SpeechHypothesizedEventArgs e)
            {
                lastHeard = e.Result.Text;
                Send("PARTIAL " + B(e.Result.Text));
            };
            stt.RecognizeCompleted += delegate (object s, RecognizeCompletedEventArgs e)
            {
                listening = false;
                if (e.Cancelled) { Send("CANCELLED"); return; }
                if (e.Error != null) { Send("ERROR " + B(e.Error.Message)); return; }
                string text = e.Result != null ? e.Result.Text : lastHeard;
                if (string.IsNullOrEmpty(text)) Send("NOTHING"); else Send("FINAL " + B(text));
            };
        }
        catch (Exception e)
        {
            stt = null;
            sttProblem = e.Message;
        }
        Send(stt != null ? "READY 1" : "READY 0 " + B(sttProblem));

        string line;
        while ((line = Console.In.ReadLine()) != null)
        {
            try { if (!Handle(line)) break; }
            catch (Exception e) { Send("ERROR " + B(e.Message)); }
        }
    }

    static bool Handle(string line)
    {
        string[] p = line.Split(' ');
        switch (p[0])
        {
            case "SAY":
                tts.SpeakAsyncCancelAll();
                Prompt prompt = new Prompt(U(p[2]));
                lock (Gate) { ids.Clear(); ids[prompt] = p[1]; }
                tts.SpeakAsync(prompt);
                return true;
            case "STOP":
                lock (Gate) { ids.Clear(); }
                tts.SpeakAsyncCancelAll();
                return true;
            case "LISTEN":
                if (stt == null) { Send("ERROR " + B("Speech recognition isn't available on this computer.")); return true; }
                if (listening) { Send("BUSY"); return true; }
                listening = true;
                lastHeard = "";
                stt.RecognizeAsync(RecognizeMode.Single);
                return true;
            case "FINISH":
                if (stt != null && listening) stt.RecognizeAsyncStop();
                return true;
            case "CANCEL":
                if (stt != null && listening) stt.RecognizeAsyncCancel();
                return true;
            case "QUIT":
                return false;
        }
        return true;
    }
}
