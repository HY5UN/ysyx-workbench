#include <am.h>
#include <klib.h>
#include <klib-macros.h>
#include <stdarg.h>

#if !defined(__ISA_NATIVE__) || defined(__NATIVE_USE_KLIB__)

// Output sink shared by printf (streams to putch) and vsnprintf (writes a buffer).
// printf must not keep a large buffer on the stack: callers such as RT-Thread
// threads may run on small stacks (e.g. 2KB main thread).
typedef struct
{
  char *buf;
  size_t size;
  size_t n;
  int to_console;
} out_t;

static int vformat(out_t *o, const char *fmt, va_list ap);

int printf(const char *fmt, ...)
{
  out_t o = {.buf = NULL, .size = 0, .n = 0, .to_console = 1};
  va_list ap;
  va_start(ap, fmt);
  int ret = vformat(&o, fmt, ap);
  va_end(ap);
  return ret;
}

int vsprintf(char *out, const char *fmt, va_list ap)
{
  return vsnprintf(out, (size_t)-1, fmt, ap);
}

int sprintf(char *out, const char *fmt, ...)
{
  va_list ap;
  va_start(ap, fmt);
  int ret = vsprintf(out, fmt, ap);
  va_end(ap);
  return ret;
}

int snprintf(char *out, size_t n, const char *fmt, ...)
{
  va_list ap;
  va_start(ap, fmt);
  int ret = vsnprintf(out, n, fmt, ap);
  va_end(ap);
  return ret;
}
static void out_char(out_t *o, char c)
{
  if (o->to_console)
    putch(c);
  else if (o->buf && o->n + 1 < o->size)
    o->buf[o->n] = c;
  o->n++;
}

int vsnprintf(char *out, size_t size, const char *fmt, va_list ap)
{
  out_t o = {.buf = out, .size = size, .n = 0, .to_console = 0};
  int ret = vformat(&o, fmt, ap);
  if (out && size > 0)
    out[o.n < size - 1 ? o.n : size - 1] = '\0';
  return ret;
}

static int vformat(out_t *o, const char *fmt, va_list ap)
{
  while (*fmt)
  {
    if (*fmt != '%')
    {
      out_char(o, *fmt++);
      continue;
    }
    fmt++;

    int zero_pad = 0;
    int width = 0;
    if (*fmt == '0')
    {
      zero_pad = 1;
      fmt++;
    }
    while (*fmt >= '0' && *fmt <= '9')
      width = width * 10 + (*fmt++ - '0');

    char spec = *fmt++;
    switch (spec)
    {
    case 's':
    {
      char *str = va_arg(ap, char *);
      if (!str)
        str = "(null)";
      while (*str)
        out_char(o, *str++);
      break;
    }
    case 'd':
    case 'i':
    {
      long long num = (long long)va_arg(ap, int);
      int neg = num < 0;
      char tmp[21];
      int i = 0;
      if (neg)
        num = -num;
      do
      {
        tmp[i++] = (char)(num % 10 + '0');
        num /= 10;
      } while (num);
      while (i < width)
        tmp[i++] = (char)(zero_pad ? '0' : ' ');
      if (neg)
        out_char(o, '-');
      while (i > 0)
        out_char(o, tmp[--i]);
      break;
    }
    case 'c':
    {
      out_char(o, (char)va_arg(ap, int));
      break;
    }
    case 'x':
    case 'X':
    {
      unsigned int num = va_arg(ap, unsigned int);
      int upper = spec == 'X';
      char tmp[9];
      int i = 0;
      if (!num)
        tmp[i++] = '0';
      while (num)
      {
        int d = (int)(num & 0xF);
        tmp[i++] = (char)(d < 10 ? d + '0' : d - 10 + (upper ? 'A' : 'a'));
        num >>= 4;
      }
      while (i < width)
        tmp[i++] = (char)(zero_pad ? '0' : ' ');
      while (i > 0)
        out_char(o, tmp[--i]);
      break;
    }
    case 'p':
    {
      uintptr_t ptr = (uintptr_t)va_arg(ap, void *);
      char tmp[9];
      int i = 0;
      if (!ptr)
        tmp[i++] = '0';
      while (ptr)
      {
        int d = (int)(ptr & 0xF);
        tmp[i++] = (char)(d < 10 ? d + '0' : d - 10 + 'a');
        ptr >>= 4;
      }
      while (i < width)
        tmp[i++] = (char)(zero_pad ? '0' : ' ');
      out_char(o, '0');
      out_char(o, 'x');
      while (i > 0)
        out_char(o, tmp[--i]);
      break;
    }
    default:
      break;
    }
  }

  return (int)o->n;
}

#endif
