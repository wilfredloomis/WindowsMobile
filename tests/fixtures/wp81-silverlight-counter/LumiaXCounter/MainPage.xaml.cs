using System.Globalization;
using System.Windows;
using Microsoft.Phone.Controls;

namespace LumiaXCounter
{
    public partial class MainPage : PhoneApplicationPage
    {
        private int count;

        public MainPage()
        {
            InitializeComponent();
        }

        private void AddButton_Click(object sender, RoutedEventArgs e)
        {
            count = Counter.Next(count);
            CountText.Text = count.ToString(CultureInfo.InvariantCulture);
        }
    }

    // In this file so the template's existing Compile item picks it up.
    public static class Counter
    {
        public static int Next(int value)
        {
            return unchecked(value + 1);
        }
    }
}
